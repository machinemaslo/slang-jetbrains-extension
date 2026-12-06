package slanglsp.editor.navigation

import com.intellij.execution.ExecutionException
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.PsiSearchScopeUtil
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.util.Processor
import com.intellij.util.QueryExecutor
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CompletionException
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.ProjectTrust
import slanglsp.language.SlangFileType

internal class MethodImplementations : QueryExecutor<PsiElement, DefinitionsScopedSearch.SearchParameters> {
    override fun execute(parameters: DefinitionsScopedSearch.SearchParameters, consumer: Processor<in PsiElement>): Boolean =
        ConformanceNavigation.targets(parameters.element, parameters.scope, deep = parameters.isCheckDeep)
            .all { consumer.process(it) }
}

internal object ConformanceNavigation {
    enum class Direction { IMPLEMENTATIONS, SUBTYPES, SUPERTYPES }

    data class HierarchyTarget(val element: PsiElement, val hasChildren: Boolean)

    fun targets(
        element: PsiElement,
        scope: SearchScope,
        direction: Direction = Direction.IMPLEMENTATIONS,
        deep: Boolean = false,
    ): List<PsiElement> = search(element, scope, direction, deep) { _, target, leaf, source, _ ->
        if (direction == Direction.IMPLEMENTATIONS) {
            ImplementationTarget(source.psi, source.document, leaf.textRange, target.label)
        } else {
            leaf
        }
    }

    fun hierarchyTargets(
        element: PsiElement,
        scope: SearchScope,
        direction: Direction,
        ancestors: Set<PsiElement>,
    ): List<HierarchyTarget> =
        search(element, scope, direction, deep = false) { view, target, leaf, _, resolver ->
            if (leaf in ancestors) return@search null

            val edges = if (direction == Direction.SUBTYPES) view.children(target.site) else view.parents(target.site)
            val hasChildren = edges.any { next ->
                ProgressManager.checkCanceled()
                val child = resolver.neighbor(next) ?: return@any false
                child !in ancestors && child != leaf && PsiSearchScopeUtil.isInScope(scope, child)
            }
            HierarchyTarget(leaf, hasChildren)
        }

    private fun <T : Any> search(
        element: PsiElement,
        scope: SearchScope,
        direction: Direction,
        deep: Boolean,
        result: (ConformanceView, TargetSite, PsiElement, TargetFile, SiteResolver) -> T?,
    ): List<T> {
        val origin = runReadActionBlocking { site(element) } ?: return emptyList()
        val project = element.project
        if (DumbService.isDumb(project) || !ProjectTrust.isTrusted(project)) return emptyList()
        val index = project.service<ConformanceIndex>()
        val revision = index.gutterRevision()
        return try {
            AnalysisDeadline.open().use {
                val view = index.view()
                var selected = origin
                if (selected !in view) {
                    val target = definition(element) ?: return emptyList()
                    selected = runReadActionBlocking { site(target) } ?: return emptyList()
                }
                val choices = linkedSetOf<TargetSite>()
                if (direction == Direction.IMPLEMENTATIONS) {
                    choices.addAll(view.methods(selected))
                }
                fun collectTypes(edges: (NavigationSite) -> Sequence<NavigationSite>) {
                    val queue = ArrayDeque(listOf(selected))
                    val found = mutableSetOf(selected)
                    while (queue.isNotEmpty()) {
                        ProgressManager.checkCanceled()
                        val from = queue.removeFirst()
                        for (to in edges(from)) {
                            if (found.add(to)) {
                                choices.add(TargetSite(to, to.name))
                                if (deep) queue.addLast(to)
                            }
                        }
                    }
                }
                if (direction != Direction.SUPERTYPES) {
                    collectTypes(view::children)
                }
                if (direction == Direction.SUPERTYPES ||
                    direction == Direction.IMPLEMENTATIONS && !view.isInterface(selected)) {
                    collectTypes(view::parents)
                }
                if (choices.isEmpty()) return emptyList()

                runReadActionBlocking {
                    if (revision != index.gutterRevision() || site(element) != origin) return@runReadActionBlocking emptyList()
                    val resolver = SiteResolver(project)
                    choices.distinctBy(TargetSite::site).mapNotNull { target ->
                        val source = resolver.file(target.site.path) ?: return@mapNotNull null
                        val leaf = source.leaf(target.site) ?: return@mapNotNull null
                        if (!PsiSearchScopeUtil.isInScope(scope, leaf)) return@mapNotNull null
                        result(view, target, leaf, source, resolver)
                    }
                }
            }
        } catch (failure: IOException) {
            unavailable(failure)
        } catch (failure: ExecutionException) {
            unavailable(failure)
        } catch (failure: CompletionException) {
            unavailable(failure)
        } catch (failure: InvalidPathException) {
            unavailable(failure)
        }
    }

    private fun unavailable(failure: Exception): List<Nothing> {
        Logger.getInstance(ConformanceNavigation::class.java).debug("Slang implementation search unavailable", failure)
        return emptyList()
    }

    private fun definition(element: PsiElement): PsiElement? {
        val (file, document, offset) = runReadActionBlocking {
            if (!element.isValid) return@runReadActionBlocking null
            val file = element.containingFile ?: return@runReadActionBlocking null
            val document = PsiDocumentManager.getInstance(element.project).getDocument(file) ?: return@runReadActionBlocking null
            Triple(file, document, element.textOffset)
        } ?: return null
        val location = UsageSearch.definitions(file, document, offset, verify = true).singleOrNull() ?: return null
        return NavigationTargets.toPsiElement(location, element.project)
    }

    private fun site(element: PsiElement): NavigationSite? {
        if (!element.isValid) return null
        val file = element.containingFile ?: return null
        val virtual = file.virtualFile ?: return null
        if (virtual.fileType !== SlangFileType || !virtual.isInLocalFileSystem) return null
        val leaf = file.findElementAt(element.textOffset) ?: return null
        if (!isSlangIdentifier(leaf) && leaf.text !in ACCESSORS) return null
        return NavigationSite(virtual.toNioPath().toAbsolutePath().normalize(), leaf.textOffset, leaf.text)
    }

    fun leaves(project: Project, targets: Collection<NavigationSite>): List<PsiElement> {
        val resolver = SiteResolver(project)
        return targets.mapNotNull(resolver::leaf)
    }

    private class TargetFile(val psi: PsiFile, val document: Document) {
        fun leaf(target: NavigationSite): PsiElement? =
            psi.findElementAt(target.offset)?.takeIf { it.textOffset == target.offset && it.textMatches(target.name) }
    }

    /** One read action owns the file and leaf observations. */
    private class SiteResolver(project: Project) {
        private val vfs = LocalFileSystem.getInstance()
        private val psi = PsiManager.getInstance(project)
        private val documents = PsiDocumentManager.getInstance(project)
        private val files = mutableMapOf<Path, TargetFile?>()
        private val neighbors by lazy(LazyThreadSafetyMode.NONE) { mutableMapOf<NavigationSite, PsiElement?>() }

        fun file(path: Path): TargetFile? {
            files[path]?.let { return it }
            if (path in files) return null

            val source = vfs.findFileByNioFile(path)?.let(psi::findFile)
            val target = source?.let { file ->
                documents.getDocument(file)?.takeIf(documents::isCommitted)?.let { TargetFile(file, it) }
            }
            if (files.size < MAX_CACHED_SITES) files[path] = target
            return target
        }

        fun leaf(target: NavigationSite): PsiElement? = file(target.path)?.leaf(target)

        fun neighbor(target: NavigationSite): PsiElement? {
            neighbors[target]?.let { return it }
            if (target in neighbors) return null

            val leaf = leaf(target)
            if (neighbors.size < MAX_CACHED_SITES) neighbors[target] = leaf
            return leaf
        }
    }

    val ACCESSORS = setOf("get", "set", "ref", "__subscript")

    private class ImplementationTarget(
        private val file: PsiFile,
        private val document: Document,
        private val range: TextRange,
        private val label: String,
    ) : NavigationPsiElement(file, range) {
        private val stamp = document.modificationStamp
        private val line = document.getLineNumber(range.startOffset) + 1

        override fun getPresentableText(): String = label
        override fun getLocationString(): String = "${file.name}:$line"
        override fun isValid(): Boolean = super.isValid() && document.modificationStamp == stamp
        override fun canNavigate(): Boolean = isValid && super.canNavigate()
        override fun equals(other: Any?): Boolean =
            other is ImplementationTarget && file == other.file && range == other.range
        override fun hashCode(): Int = 31 * file.hashCode() + range.hashCode()
    }
}

private const val MAX_CACHED_SITES = 1024
