package slanglsp.gpu.validation

import com.intellij.openapi.progress.ProgressManager
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState
import slanglsp.gpu.connections.ResourceDeclaration
import slanglsp.gpu.model.Address
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.buffers.LayoutChange
import slanglsp.settings.project.SourceAnalysisSettings

internal class CompiledBufferLayout(
    val target: String,
    val record: BufferRecord,
    val address: Address.Vulkan?,
)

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
    return CompiledBufferLayout(target, record(name) ?: return null, address)
}

internal class TargetLayoutChange(val layout: CompiledBufferLayout, val change: LayoutChange)

/** A target label must identify one current build of the same translation unit and entry. */
internal fun CompiledBufferLayout.changes(
    active: ValidationReport,
    reports: List<ValidationReport>,
    settings: (ValidationReport) -> SourceAnalysisSettings,
    currentLayout: (ValidationReport) -> CompiledBufferLayout?,
): List<TargetLayoutChange> {
    val source = active.target
    val inputs = active.result?.inputs ?: return emptyList()
    val options = settings(active)
    val peers = mutableMapOf<String, CompiledBufferLayout?>()
    for (report in reports) {
        ProgressManager.checkCanceled()
        if (report.variant == active.variant || report.state != ValidationState.PASSED ||
            report.target.file != source.file || report.target.entry != source.entry || report.target.stage != source.stage ||
            report.result?.inputs != inputs || settings(report) != options
        ) continue
        val peer = currentLayout(report) ?: continue
        if (peer.target == target) continue
        peers[peer.target] = if (peer.target in peers) null else peer
    }
    return peers.toSortedMap().values.mapNotNull { peer ->
        if (peer == null) return@mapNotNull null
        record.layoutChange(peer.record)?.let { TargetLayoutChange(peer, it) }
    }
}
