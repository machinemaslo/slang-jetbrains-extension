package slanglsp.editor.documentation

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.lang.ref.SoftReference
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.build.ShaderVariant
import slanglsp.build.discoveredTargets
import slanglsp.build.discoveryTracker
import slanglsp.build.effectiveVariant
import slanglsp.build.targets.shaderOutput
import slanglsp.editor.inspections.packing.PackingDefaults
import slanglsp.editor.inspections.packing.PackingFile
import slanglsp.editor.inspections.packing.PackingGraph
import slanglsp.editor.inspections.packing.PackingTypes
import slanglsp.editor.inspections.packing.Record
import slanglsp.editor.inspections.packing.defaultPacking
import slanglsp.editor.inspections.packing.packingDefaults
import slanglsp.language.dependencies.BranchState
import slanglsp.language.dependencies.DependencyBranches
import slanglsp.language.dependencies.DependencyBudget
import slanglsp.language.dependencies.DependencyPaths
import slanglsp.language.dependencies.MODULE_HEADER
import slanglsp.language.dependencies.ShaderDependencies
import slanglsp.language.dependencies.dependencyReferences
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

internal data class LayoutContext(
    val variant: ShaderVariant,
    val analysis: SourceAnalysisSettings,
    val discovery: Long,
    val indexing: Boolean,
)

internal fun layoutContext(project: Project): LayoutContext {
    val settings = ProjectSettings.getInstance(project)
    return LayoutContext(
        settings.activeShaderVariant(), settings.sourceAnalysisSettings(),
        discoveryTracker(project).modificationCount, DumbService.isDumb(project),
    )
}

private fun ShaderVariant.layoutDefaults(): PackingDefaults? {
    // The editor has a selected output even when the inspection is set to auto-detect build scripts.
    val packing = defaultPacking(target) ?: return null
    return packingDefaults(packing, rowMajor = false)
}

private val defaultRecipe = ShaderVariant()
private const val MAX_LAYOUT_FILES = 64
private const val MAX_LAYOUT_BYTES = 2L * 1024 * 1024

internal fun PsiFile.withinLayoutLimit(): Boolean =
    (virtualFile?.length ?: 0L) <= MAX_LAYOUT_BYTES && viewProvider.contents.length <= MAX_LAYOUT_BYTES

internal class LayoutSources(
    val types: PackingTypes,
    val output: String?,
    private val files: Map<PsiFile, PackingFile>,
) {
    fun record(file: PsiFile, offset: Int): Record? = files[file]?.records?.singleOrNull { it.name.start == offset }

    @Synchronized
    fun payload(file: PsiFile, name: String): Pair<PsiFile, Record>? {
        val key = types.payloadKey(files.getValue(file), name)
        if (types.layouts(key).isEmpty()) return null
        for ((owner, source) in files) {
            val record = source.records.singleOrNull { types.key(it) == key } ?: continue
            return owner to record
        }
        return null
    }
}

private data class LayoutRequest(
    val file: PsiFile,
    val stamp: Long,
    val context: LayoutContext,
    val origin: VirtualFile?,
    val revision: ProjectSlangChanges.Revision,
    val vfs: Long,
    val edits: Long,
)

/** Keep one closure per project; overlapping closures can otherwise retain each other's PSI and type maps. */
@Service(Service.Level.PROJECT)
internal class LayoutCache {
    @Volatile
    private var previous: SoftReference<Pair<LayoutRequest, LayoutSources?>>? = null

    fun resolve(file: PsiFile, origin: VirtualFile?): LayoutSources? {
        val project = file.project
        val request = LayoutRequest(
            file, file.modificationStamp, layoutContext(project), origin, project.service<ProjectSlangChanges>().projectRevision(),
            VirtualFileManager.getInstance().modificationCount, service<LocalSourceChanges>().modificationCount,
        )
        previous?.get()?.takeIf { it.first == request }?.let { return it.second }
        val result = collect(request)
        previous = SoftReference(request to result)
        return result
    }
}

internal fun layoutSource(file: PsiFile): PackingFile = CachedValuesManager.getCachedValue(file) {
    CachedValueProvider.Result.create(PackingFile(file.viewProvider.contents), file)
}

private fun collect(request: LayoutRequest): LayoutSources? {
    val file = request.file
    val project = file.project
    val context = request.context
    val active = context.variant
    val defaults = active.layoutDefaults() ?: return null
    val manager = PsiManager.getInstance(project)
    val documents = PsiDocumentManager.getInstance(project)
    val paths = DependencyPaths(project, context.analysis)
    val budget = DependencyBudget(MAX_LAYOUT_FILES, MAX_LAYOUT_BYTES)
    val branches = DependencyBranches(context.analysis.predefinedMacros, paths, budget)
    val pending = ArrayDeque<PsiFile>()
    val queued = mutableSetOf<VirtualFile>()
    pending.add(file)
    val declaration = file.virtualFile
    if (declaration != null) {
        if (!budget.accept(declaration)) return null
        queued.add(declaration)
    }
    if (!context.indexing && declaration != null) {
        // A use in one translation unit has a narrower context than the shared declaration.
        val consumers = ShaderDependencies.boundedImporters(file, context.analysis, budget) ?: return null
        val origin = request.origin?.takeUnless { it == declaration }
        if (origin != null && origin !in consumers) return null
        for (root in if (origin == null) consumers else setOf(origin)) {
            queued.add(root)
            pending.add(manager.findFile(root) ?: return null)
        }
    }
    val files = linkedMapOf<PsiFile, PackingFile>()
    val recipes = mutableMapOf<PackingFile, PackingDefaults>()
    val outputs = mutableSetOf<String>()
    while (pending.isNotEmpty()) {
        ProgressManager.checkCanceled()
        val current = pending.removeFirst()
        val document = documents.getCachedDocument(current)
        if (document != null && !documents.isCommitted(document)) return null
        val virtual = current.virtualFile
        val source = layoutSource(current)
        files[current] = source
        if (active == defaultRecipe) {
            val discovered = discoveredTargets(current)
            if (discovered.isEmpty() && source.entryPoint) {
                outputs.add(active.target)
                recipes[source] = defaults
            }
            for (target in discovered) {
                val recipe = effectiveVariant(project, target, active)
                outputs.add(recipe.target)
                // Even an unbound record can otherwise fall back to a plausible scalar layout.
                recipes.merge(source, recipe.layoutDefaults() ?: return null, PackingDefaults::merge)
            }
        }
        if (virtual == null || context.indexing || source.dependencies.isEmpty()) continue
        for ((key, references) in dependencyReferences(current.viewProvider.contents)) {
            if (key == MODULE_HEADER) continue
            for (reference in references) {
                ProgressManager.checkCanceled()
                if (reference.conditional) {
                    val state = branches.state(virtual, reference.offset)
                    if (budget.exceeded || state == BranchState.UNKNOWN) return null
                    if (state == BranchState.INACTIVE) continue
                }
                val dependency = paths.resolve(virtual, reference) ?: continue
                if (!queued.add(dependency)) continue
                if (!budget.accept(dependency)) return null
                pending.add(manager.findFile(dependency) ?: return null)
            }
        }
    }
    val graph = PackingGraph(files.mapKeys { it.key.virtualFile?.path ?: it.key.name })
    val propagated = graph.propagate(recipes)
    val types = PackingTypes(files.values, graph) { propagated[it] ?: defaults }
    val output = outputs.ifEmpty { setOf(active.target) }.map { shaderOutput(it)?.id }.distinct().singleOrNull()
    return LayoutSources(types, output, files)
}
