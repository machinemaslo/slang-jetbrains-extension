package slanglsp.language.dependencies

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import slanglsp.language.SlangFileType
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

internal data class DependencySite(val file: VirtualFile, val offset: Int, val length: Int)

private fun DependencyReference.site(file: VirtualFile) = DependencySite(file, offset, length)

/** Charge candidates, guard headers and forward edges once per preview, including unsaved growth. */
internal class DependencyBudget(private val maxFiles: Int, private var bytes: Long) {
    private val seen = hashSetOf<VirtualFile>()
    var exceeded = false
        private set

    fun accept(file: VirtualFile): Boolean {
        if (exceeded) return false
        if (seen.add(file)) {
            val document = FileDocumentManager.getInstance().getCachedDocument(file)
            bytes -= maxOf(file.length, document?.textLength?.toLong() ?: 0L)
            exceeded = bytes < 0 || seen.size > maxFiles
        }
        return !exceeded
    }
}

/** Call under a smart read action. Each walk shares resolution results only for the duration of that read. */
internal object ShaderDependencies {
    fun directImporters(file: PsiFile): List<DependencySite> {
        val target = target(file) ?: return emptyList()
        return Query(file.project).importers(target).sortedWith(compareBy({ it.file.path }, { it.offset }))
    }

    /** Compilation candidates include paths through guards the source evaluator cannot decide. */
    fun affectedFiles(file: PsiFile): Set<VirtualFile> =
        affectedFiles(file, ProjectSettings.getInstance(file.project).sourceAnalysisSettings())

    fun affectedFiles(file: PsiFile, settings: SourceAnalysisSettings): Set<VirtualFile> =
        traverse(file, settings, includeUnknown = true)

    /** A preview must discard the whole result if an index query or module walk exceeds its budget. */
    fun boundedImporters(file: PsiFile, settings: SourceAnalysisSettings, maxFiles: Int, maxBytes: Long): Set<VirtualFile>? =
        boundedImporters(file, settings, DependencyBudget(maxFiles, maxBytes))

    fun boundedImporters(file: PsiFile, settings: SourceAnalysisSettings, budget: DependencyBudget): Set<VirtualFile>? =
        traverse(file, settings, includeUnknown = true, budget).takeUnless { budget.exceeded }

    fun verifiedFiles(file: PsiFile): Set<VirtualFile> =
        traverse(file, ProjectSettings.getInstance(file.project).sourceAnalysisSettings(), includeUnknown = false)

    private fun traverse(
        file: PsiFile,
        settings: SourceAnalysisSettings,
        includeUnknown: Boolean,
        budget: DependencyBudget? = null,
    ): Set<VirtualFile> {
        val target = target(file) ?: return emptySet()
        if (budget?.accept(target) == false) return emptySet()
        val query = Query(file.project, settings, includeUnknown, budget)
        val pending = ArrayDeque<VirtualFile>()
        val visited = linkedSetOf(target)
        pending.add(target)
        while (pending.isNotEmpty() && budget?.exceeded != true) {
            ProgressManager.checkCanceled()
            for (site in query.importers(pending.removeFirst())) {
                if (visited.add(site.file)) pending.add(site.file)
            }
        }
        visited.remove(target)
        return visited
    }

    private fun target(file: PsiFile): VirtualFile? {
        if (!file.isValid || DumbService.isDumb(file.project)) return null
        return file.virtualFile?.takeIf { it.isValid && !it.isDirectory }
    }

    private class Query(
        private val project: Project,
        settings: SourceAnalysisSettings = ProjectSettings.getInstance(project).sourceAnalysisSettings(),
        private val includeUnknown: Boolean = false,
        private val budget: DependencyBudget? = null,
    ) {
        private val index = FileBasedIndex.getInstance()
        private val scope = GlobalSearchScope.projectScope(project)
        private val paths = DependencyPaths(project, settings)
        private val branches = DependencyBranches(settings.predefinedMacros, paths, budget)
        private val resolved = mutableMapOf<String, Map<VirtualFile, List<DependencySite>>>()
        private val outgoing = mutableMapOf<VirtualFile, Map<String, List<DependencyReference>>>()

        fun importers(target: VirtualFile): List<DependencySite> = buildList {
            val key = dependencyKey(target.name)
            addAll(resolved.getOrPut(key) { resolve(key) }[target].orEmpty())
            if (budget?.exceeded == true) return@buildList
            val references = references(target)
            if (references.values.none { group -> group.any { it.kind == DependencyKind.PART } }) return@buildList
            val headers = headers(target)
            val names = headers.filter { it.kind == DependencyKind.MODULE && accepts(target, it) }
                .mapTo(mutableSetOf()) { it.moduleName }
            // An uncertain declaration may replace the implicit filename-based module.
            if (headers.isEmpty() || includeUnknown && headers.none { state(target, it) == BranchState.ACTIVE }) {
                names.add(target.nameWithoutExtension)
            }
            for (name in names) {
                if (budget?.exceeded == true) break
                addAll(implementations(target, name))
            }
        }

        private fun state(file: VirtualFile, reference: DependencyReference): BranchState =
            if (reference.conditional) branches.state(file, reference.offset) else BranchState.ACTIVE

        private fun accepts(file: VirtualFile, reference: DependencyReference): Boolean = when (state(file, reference)) {
            BranchState.ACTIVE -> true
            BranchState.UNKNOWN -> includeUnknown
            BranchState.INACTIVE -> false
        }

        private fun resolve(key: String): Map<VirtualFile, List<DependencySite>> {
            val candidates = mutableMapOf<VirtualFile, List<DependencyReference>>()
            index.processValues(dependencyIndex, key, null, { source, references ->
                if (budget?.accept(source) == false) return@processValues false
                candidates[source] = references
                true
            }, scope)
            if (budget?.exceeded == true) return emptyMap()

            // Path lookup can consult the filename index. Never nest that inside an index processor.
            val sites = mutableMapOf<VirtualFile, MutableList<DependencySite>>()
            for ((source, references) in candidates) {
                for (reference in references) {
                    ProgressManager.checkCanceled()
                    if (budget?.exceeded == true) return emptyMap()
                    if (!accepts(source, reference)) continue
                    val target = paths.resolve(source, reference) ?: continue
                    if (target != source) sites.getOrPut(target) { mutableListOf() }.add(reference.site(source))
                }
            }
            return sites
        }

        private fun references(file: VirtualFile): Map<String, List<DependencyReference>> = outgoing.getOrPut(file) {
            if (file.fileType === SlangFileType && scope.contains(file)) index.getFileData(dependencyIndex, file, project)
            else emptyMap()
        }

        private fun headers(file: VirtualFile): List<DependencyReference> =
            references(file)[MODULE_HEADER].orEmpty().filter { state(file, it) != BranchState.INACTIVE }

        // A module's declared name need not match its filename. Follow its active include chain
        // to verify ownership instead of attaching every same-named implementing declaration.
        private fun implementations(root: VirtualFile, module: String): List<DependencySite> = buildList {
            val pending = ArrayDeque<VirtualFile>()
            val visited = hashSetOf(root)
            pending.add(root)
            while (pending.isNotEmpty()) {
                val source = pending.removeFirst()
                for (group in references(source).values) {
                    for (reference in group) {
                        ProgressManager.checkCanceled()
                        if (reference.kind != DependencyKind.PART || !accepts(source, reference)) continue
                        val part = paths.resolve(source, reference) ?: continue
                        if (budget?.accept(part) == false) return@buildList
                        if (!visited.add(part)) continue
                        for (implementing in headers(part)) {
                            if (implementing.kind != DependencyKind.IMPLEMENTING || implementing.moduleName != module) continue
                            if (!accepts(part, implementing)) continue
                            add(implementing.site(part))
                            pending.add(part)
                        }
                    }
                }
            }
        }
    }
}
