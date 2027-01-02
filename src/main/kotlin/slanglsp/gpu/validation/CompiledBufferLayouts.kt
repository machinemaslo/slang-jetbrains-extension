package slanglsp.gpu.validation

import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.build.CompilationEvidence
import slanglsp.build.ShaderCompiler
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState
import slanglsp.gpu.connections.ResourceDeclaration
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.gpu.model.Address
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.buffers.LayoutChange
import slanglsp.language.directiveAwareTokens
import slanglsp.settings.project.ProjectSettings

internal class CompiledBufferLayout(
    val target: String,
    val record: BufferRecord,
    val address: Address.Vulkan?,
)

/** A short-lived view under read access. Never retain the artifact in PSI caches. */
internal class CurrentBuffers(
    val report: ValidationReport,
    val reports: List<ValidationReport>,
    val evidence: CompilationEvidence,
    val declarations: ShaderDeclarations,
    private val validation: ShaderValidation,
    private val compiler: ShaderCompiler,
    private val publication: Long,
    private val revision: Long,
) {
    fun current() = validation.revision.value == publication && compiler.dependencyRevision == revision

    fun evidenceFor(build: ValidationReport): CompilationEvidence? {
        val result = build.result ?: return null
        return compiler.currentEvidence(build.target, build.variant, result)
    }

    fun peer() = validation.linkedStage(report)

    fun resource(name: String, offset: Int): CompiledBufferLayout? {
        val declaration = declarations.unique(name)?.takeIf { it.offset == offset } ?: return null
        return evidence.artifact.bufferLayout(declaration)?.takeIf { current() }
    }

    /** No emitted use permits a calculation. A partial or conflicting set cannot describe the structure. */
    fun forStructure(name: String): List<CompiledBufferLayout>? {
        val uses = declarations.resources.filter { it.argument == name }
        if (uses.any { declarations.unique(it.name) == null }) return null
        val matches = uses.mapNotNull { resource(it.name, it.offset) }
        if (matches.size != uses.size && (matches.isNotEmpty() || uses.any { evidence.artifact.record(it.name) != null })) return null
        return matches.takeIf { current() }
    }
}

internal fun PsiFile.currentBuffers(origin: VirtualFile? = null): CurrentBuffers? {
    val validation = project.serviceIfCreated<ShaderValidation>() ?: return null
    val compiler = project.serviceIfCreated<ShaderCompiler>() ?: return null
    val source = virtualFile ?: return null
    val publication = validation.revision.value
    val revision = compiler.dependencyRevision
    val active = ProjectSettings.getInstance(project).activeShaderVariant()
    val reports = validation.evidenceReports(source)
    val report = reports.singleOrNull { it.variant == active && (origin == null || it.target.file == origin) } ?: return null
    if (report.state != ValidationState.PASSED || viewProvider.contents.length > 2 * 1024 * 1024) return null
    if (source !in report.result?.inputs.orEmpty()) return null
    val evidence = compiler.currentEvidence(report.target, active, report.result ?: return null) ?: return null
    val declarations = CachedValuesManager.getCachedValue(this) {
        CachedValueProvider.Result.create(ShaderDeclarations(directiveAwareTokens(viewProvider.contents).toList()), this)
    }
    return CurrentBuffers(report, reports, evidence, declarations, validation, compiler, publication, revision)
}

internal fun PipelineArtifact.bufferLayout(declaration: ResourceDeclaration): CompiledBufferLayout? {
    val name = declaration.name
    val target = when (this) {
        is PipelineArtifact.Spirv -> "SPIR-V"
        is PipelineArtifact.Buffers -> "DXIL"
        is PipelineArtifact.DirectX -> if (module.dxil) "DXIL" else return null
        is PipelineArtifact.Cpp -> "C++"
        is PipelineArtifact.Source -> return null
    }
    val address = if (this is PipelineArtifact.Spirv) {
        val binding = module.bufferAddress(name) ?: return null
        if (declaration.address != null && declaration.address != binding) return null
        binding
    } else null
    val record = record(name) ?: return null
    if (record.resourceType != declaration.type) return null
    if (declaration.address is Address.Register) {
        val register = when (this) {
            is PipelineArtifact.DirectX -> layouts?.register(name)
            is PipelineArtifact.Buffers -> layouts.register(name)
            else -> null
        }
        if (register != declaration.address) return null
    }
    return CompiledBufferLayout(target, record, address)
}

internal class TargetLayoutChange(val layout: CompiledBufferLayout, val change: LayoutChange)

/** A target label must identify one current build of the same translation unit and entry. */
internal fun CompiledBufferLayout.changes(
    active: ValidationReport,
    reports: List<ValidationReport>,
    declaration: ResourceDeclaration,
    evidence: CompilationEvidence,
    currentEvidence: (ValidationReport) -> CompilationEvidence?,
): List<TargetLayoutChange> {
    val peers = mutableMapOf<String, CompiledBufferLayout?>()
    for (report in reports) {
        ProgressManager.checkCanceled()
        if (report.variant == active.variant || report.state != ValidationState.PASSED || report.target.file != active.target.file) continue
        val current = currentEvidence(report) ?: continue
        if (!evidence.sameDeclarationContext(current)) continue
        val peer = current.artifact.bufferLayout(declaration) ?: continue
        if (peer.target == target) continue
        peers[peer.target] = if (peer.target in peers) null else peer
    }
    return peers.toSortedMap().values.mapNotNull { peer ->
        if (peer == null) return@mapNotNull null
        record.layoutChange(peer.record)?.let { TargetLayoutChange(peer, it) }
    }
}
