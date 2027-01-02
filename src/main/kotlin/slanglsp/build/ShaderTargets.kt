package slanglsp.build

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import slanglsp.language.ShaderEntryPoint
import slanglsp.language.SlangFileType
import slanglsp.language.SourceDeclarations
import slanglsp.language.dependencies.BranchState
import slanglsp.language.dependencies.DependencyBranches
import slanglsp.language.dependencies.DependencyPaths
import slanglsp.language.dependencies.ShaderDependencies
import slanglsp.language.filePresentation
import slanglsp.settings.project.ProjectSettings

internal data class ShaderTarget(val file: VirtualFile, val entry: String, val stage: String, val offset: Int)

private val defaultVariant = ShaderVariant()

private fun ShaderVariant.withLimitsFrom(other: ShaderVariant) = copy(
    maxGroupX = other.maxGroupX, maxGroupY = other.maxGroupY, maxGroupZ = other.maxGroupZ,
    maxInvocations = other.maxInvocations, maxSharedBytes = other.maxSharedBytes,
)

internal fun ShaderVariant.usesDiscovery() = this == defaultVariant || withLimitsFrom(defaultVariant) == defaultVariant

/** A recorded command is scoped to one translation unit. Never copy its defines to other entries. */
internal fun effectiveVariant(project: Project, target: ShaderTarget, variant: ShaderVariant): ShaderVariant =
    if (variant.usesDiscovery()) discoveredVariant(project, target)?.withLimitsFrom(variant) ?: variant else variant

internal class TargetSelection(val active: List<ShaderTarget>, uncertain: List<ShaderTarget>) {
    private fun key(target: ShaderTarget) = Triple(target.file, target.entry, target.stage)

    // The command line selects a name and stage; the editor still needs individual declaration offsets.
    val builds = active.distinctBy(::key)
    val unresolved = if (uncertain.isEmpty()) emptyList() else {
        val selected = builds.mapTo(hashSetOf(), ::key)
        uncertain.filter { selected.add(key(it)) }
    }
}

/** Source candidates for navigation. A file dependency does not prove a call path. */
internal object ShaderTargets {
    fun entries(file: PsiFile): List<ShaderEntryPoint> {
        if (!file.isValid || file.fileType !== SlangFileType || file.virtualFile == null) return emptyList()
        val documents = PsiDocumentManager.getInstance(file.project)
        val document = documents.getCachedDocument(file)
        val declarations = if (document != null && !documents.isCommitted(document)) {
            SourceDeclarations(document.immutableCharSequence).entryPoints()
        } else {
            filePresentation(file).entryPoints
        }
        val discovered = discoveredTargets(file)
        if (discovered.isEmpty()) return declarations
        val merged = declarations.associateByTo(linkedMapOf()) { it.offset }
        for ((_, name, stage, offset) in discovered) {
            val existing = merged[offset]
            if (existing == null) merged[offset] = ShaderEntryPoint(name, offset, listOf(stage))
            else if (name == existing.name && stage !in existing.stages) {
                merged[offset] = existing.copy(stages = existing.stages + stage)
            }
        }
        return merged.values.sortedBy { it.offset }
    }

    fun declared(file: PsiFile): List<ShaderTarget> {
        val source = file.virtualFile ?: return emptyList()
        return entries(file).flatMap { entry ->
            entry.stages.map { stage -> ShaderTarget(source, entry.name, stage, entry.offset) }
        }
    }

    fun active(
        project: Project,
        candidates: Collection<ShaderTarget>,
        variant: ShaderVariant? = null,
    ): List<ShaderTarget> = selection(project, candidates, variant ?: activeVariant(project)).active

    private fun activeVariant(project: Project) = ProjectSettings.getInstance(project).activeShaderVariant()

    fun selection(
        project: Project,
        candidates: Collection<ShaderTarget>,
        variant: ShaderVariant,
    ): TargetSelection {
        val guards = mutableMapOf<ShaderVariant, DependencyBranches>()
        val active = linkedSetOf<ShaderTarget>()
        val uncertain = mutableListOf<ShaderTarget>()
        for (target in candidates) {
            ProgressManager.checkCanceled()
            val recipe = effectiveVariant(project, target, variant)
            val branches = guards.getOrPut(recipe) {
                val settings = analysisSettings(project, recipe)
                DependencyBranches(settings.predefinedMacros, DependencyPaths(project, settings))
            }
            when (branches.state(target.file, target.offset)) {
                BranchState.ACTIVE -> active.add(target)
                BranchState.UNKNOWN -> uncertain.add(target)
                BranchState.INACTIVE -> Unit
            }
        }
        return TargetSelection(active.toList(), uncertain)
    }

    /** slangc selects a stage by name, so one invocation covers identical command-line targets. */
    fun builds(project: Project, candidates: Collection<ShaderTarget>, variant: ShaderVariant = activeVariant(project)) =
        selection(project, candidates, variant).builds

    fun affected(file: PsiFile, variant: ShaderVariant = activeVariant(file.project)): List<ShaderTarget> =
        affected(file.project, file.virtualFile, file, variant)

    /** Deleted files and non-PSI headers still have compiler-recorded consumers. */
    fun affected(project: Project, source: VirtualFile?, file: PsiFile?, variant: ShaderVariant): List<ShaderTarget> {
        val manager = PsiManager.getInstance(project)
        val compiler = project.getServiceIfCreated(ShaderCompiler::class.java)
        val variants = if (variant.usesDiscovery()) {
            discoveredVariants(project).mapTo(linkedSetOf(variant)) { it.withLimitsFrom(variant) }
        } else setOf(variant)
        val declarations = mutableMapOf<VirtualFile, List<ShaderTarget>>()
        val result = file?.let(::declared).orEmpty().toMutableList()
        val state = ProjectSettings.getInstance(project).state
        for ((settings, recipes) in variants.groupBy { state.sourceAnalysisSettings(it) }) {
            ProgressManager.checkCanceled()
            val matching = recipes.toHashSet()
            val sources = file?.let { ShaderDependencies.affectedFiles(it, settings) }.orEmpty().toMutableSet()
            if (compiler != null && source != null) {
                for (recipe in recipes) sources.addAll(compiler.schedulingConsumers(source, recipe))
            }
            for (dependent in sources.sortedBy { it.path }) {
                ProgressManager.checkCanceled()
                val candidates = declarations.getOrPut(dependent) { manager.findFile(dependent)?.let(::declared).orEmpty() }
                candidates.filterTo(result) { effectiveVariant(project, it, variant) in matching }
            }
        }
        return result.distinct()
    }
}
