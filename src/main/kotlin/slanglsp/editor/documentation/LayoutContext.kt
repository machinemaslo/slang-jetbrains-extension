package slanglsp.editor.documentation

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.build.ShaderVariant
import slanglsp.build.discoveredTargets
import slanglsp.build.discoveryTracker
import slanglsp.build.effectiveVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.editor.inspections.packing.PackingDefaults
import slanglsp.editor.inspections.packing.PackingFile
import slanglsp.editor.inspections.packing.PackingGraph
import slanglsp.editor.inspections.packing.PackingTarget
import slanglsp.editor.inspections.packing.PackingTypes
import slanglsp.editor.inspections.packing.Record
import slanglsp.editor.inspections.packing.packingDefaults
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

private fun ShaderVariant.layoutDefaults(): PackingDefaults {
    // The editor has a selected output even when the inspection is set to auto-detect build scripts.
    val packing = if (target == ShaderOutput.SPIRV.id) PackingTarget.VULKAN else PackingTarget.AUTO
    return packingDefaults(packing, rowMajor = false)
}

private val defaultRecipe = ShaderVariant()
private const val MAX_LAYOUT_FILES = 64
private const val MAX_LAYOUT_BYTES = 2L * 1024 * 1024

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
    val context: LayoutContext,
    val origin: VirtualFile?,
    val revision: ProjectSlangChanges.Revision,
)

/** Keep a single dependency closure per declaration file. Switching variants reuses parsed source only. */
internal class LayoutSource(val source: PackingFile) {
    @Volatile
    private var previous: Pair<LayoutRequest, LayoutSources?>? = null

    fun resolve(file: PsiFile, origin: VirtualFile?): LayoutSources? {
        val project = file.project
        val request = LayoutRequest(layoutContext(project), origin, project.service<ProjectSlangChanges>().projectRevision())
        previous?.takeIf { it.first == request }?.let { return it.second }
        val result = collect(file, request)
        previous = request to result
        return result
    }
}

internal fun layoutSource(file: PsiFile): LayoutSource = CachedValuesManager.getCachedValue(file) {
    CachedValueProvider.Result.create(LayoutSource(PackingFile(file.viewProvider.contents)), file)
}

private fun collect(file: PsiFile, request: LayoutRequest): LayoutSources? {
    val project = file.project
    val context = request.context
    val active = context.variant
    val defaults = active.layoutDefaults()
    if (defaults.unsupported) return null
    val manager = PsiManager.getInstance(project)
    val paths = DependencyPaths(project, context.analysis)
    val pending = ArrayDeque<PsiFile>()
    pending.add(file)
    if (!context.indexing && file.virtualFile != null) {
        // A use in one translation unit has a narrower context than the shared declaration.
        val consumers = ShaderDependencies.boundedImporters(file, context.analysis, MAX_LAYOUT_FILES, MAX_LAYOUT_BYTES)
            ?: return null
        val roots = request.origin?.takeIf { it != file.virtualFile && it in consumers }?.let(::setOf) ?: consumers
        if (roots.size >= MAX_LAYOUT_FILES) return null
        for (root in roots) pending.add(manager.findFile(root) ?: return null)
    }
    val files = linkedMapOf<PsiFile, PackingFile>()
    val recipes = mutableMapOf<PackingFile, PackingDefaults>()
    val outputs = mutableSetOf<String>()
    var budget = MAX_LAYOUT_BYTES
    while (pending.isNotEmpty()) {
        ProgressManager.checkCanceled()
        val current = pending.removeFirst()
        if (current in files) continue
        val virtual = current.virtualFile
        budget -= maxOf(virtual?.length ?: 0L, current.textLength.toLong())
        if (budget < 0 || files.size >= MAX_LAYOUT_FILES) return null
        val source = layoutSource(current).source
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
                recipes.merge(source, recipe.layoutDefaults(), PackingDefaults::merge)
            }
        }
        if (virtual == null || context.indexing || source.dependencies.isEmpty()) continue
        for ((key, references) in dependencyReferences(current.viewProvider.contents)) {
            if (key == MODULE_HEADER) continue
            for (reference in references) {
                val dependency = paths.resolve(virtual, reference) ?: continue
                manager.findFile(dependency)?.let(pending::add)
            }
        }
    }
    val graph = PackingGraph(files.mapKeys { it.key.virtualFile?.path ?: it.key.name })
    val propagated = graph.propagate(recipes)
    val types = PackingTypes(files.values, graph) { propagated[it] ?: defaults }
    return LayoutSources(types, outputs.ifEmpty { setOf(active.target) }.singleOrNull(), files)
}
