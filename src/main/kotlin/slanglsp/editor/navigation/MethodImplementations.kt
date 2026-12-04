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
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.Processor
import com.intellij.util.QueryExecutor
import java.io.IOException
import java.nio.file.InvalidPathException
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

    fun targets(
        element: PsiElement,
        scope: SearchScope,
        direction: Direction = Direction.IMPLEMENTATIONS,
        deep: Boolean = false,
    ): List<PsiElement> {
        val origin = runReadActionBlocking { site(element) } ?: return emptyList()
        val project = element.project
        if (DumbService.isDumb(project) || !ProjectTrust.isTrusted(project)) return emptyList()
        val revision = PsiModificationTracker.getInstance(project).modificationCount
        return try {
            AnalysisDeadline.open().use {
                val graphs = project.service<ConformanceIndex>().graphs()
                var selected = origin
                if (graphs.none { selected in it.implementations || selected in it.requirements || selected in it.interfaces ||
                        selected in it.parents || selected in it.children }) {
                    val target = definition(element) ?: return emptyList()
                    selected = runReadActionBlocking { site(target) } ?: return emptyList()
                }
                val choices = linkedSetOf<TargetSite>()
                if (direction == Direction.IMPLEMENTATIONS) {
                    for (graph in graphs) {
                        choices.addAll(graph.implementations[selected].orEmpty())
                        choices.addAll(graph.requirements[selected].orEmpty())
                    }
                }
                fun collectTypes(edges: (ConformanceGraph) -> Map<NavigationSite, Set<NavigationSite>>) {
                    val queue = ArrayDeque(listOf(selected))
                    val found = mutableSetOf(selected)
                    while (queue.isNotEmpty()) {
                        ProgressManager.checkCanceled()
                        val from = queue.removeFirst()
                        for (graph in graphs) {
                            for (to in edges(graph)[from].orEmpty()) {
                                if (found.add(to)) {
                                    choices.add(TargetSite(to, to.name))
                                    if (deep) queue.addLast(to)
                                }
                            }
                        }
                    }
                }
                if (direction != Direction.SUPERTYPES) {
                    collectTypes(ConformanceGraph::children)
                }
                if (direction == Direction.SUPERTYPES ||
                    direction == Direction.IMPLEMENTATIONS && graphs.none { selected in it.interfaces }) {
                    collectTypes(ConformanceGraph::parents)
                }
                runReadActionBlocking {
                    if (revision != PsiModificationTracker.getInstance(project).modificationCount ||
                        site(element) != origin) return@runReadActionBlocking emptyList()
                    choices.distinctBy(TargetSite::site).mapNotNull { (target, label) ->
                        val leaf = leaf(project, target) ?: return@mapNotNull null
                        if (!PsiSearchScopeUtil.isInScope(scope, leaf)) return@mapNotNull null
                        if (direction == Direction.IMPLEMENTATIONS) {
                            val psi = leaf.containingFile
                            val document = PsiDocumentManager.getInstance(project).getDocument(psi) ?: return@mapNotNull null
                            ImplementationTarget(psi, document, leaf.textRange, label)
                        } else {
                            // The hierarchy model creates smart pointers for each node.
                            leaf
                        }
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

    private fun unavailable(failure: Exception): List<PsiElement> {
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

    fun leaf(project: Project, target: NavigationSite): PsiElement? {
        val file = LocalFileSystem.getInstance().findFileByNioFile(target.path) ?: return null
        val psi = PsiManager.getInstance(project).findFile(file) ?: return null
        val documents = PsiDocumentManager.getInstance(project)
        val document = documents.getDocument(psi) ?: return null
        if (!documents.isCommitted(document)) return null
        return psi.findElementAt(target.offset)?.takeIf { it.textOffset == target.offset && it.textMatches(target.name) }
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
