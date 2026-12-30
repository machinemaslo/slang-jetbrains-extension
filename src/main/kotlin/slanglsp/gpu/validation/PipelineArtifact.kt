package slanglsp.gpu.validation

import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.gpu.validation.directx.DirectXInterface
import slanglsp.gpu.validation.directx.descriptorConflict
import slanglsp.gpu.validation.directx.directXInterface
import slanglsp.gpu.validation.directx.firstConflict
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.gpu.validation.spirv.compiledInterface
import slanglsp.gpu.validation.spirv.problems

internal const val MAX_INTERFACE_BYTES = 4 * 1024 * 1024

/** Only an emitted binary can supply pipeline facts. Source outputs have no final interface. */
internal sealed interface PipelineArtifact {
    class Spirv(val module: CompiledInterface) : PipelineArtifact
    class DirectX(val module: DirectXInterface) : PipelineArtifact
}

internal fun hasPipelineDecoder(target: String) = target == "spirv" || target == "dxil" || target == "dxbc"

internal fun readPipelineArtifact(binary: Path, target: String, entry: String, stage: String): PipelineArtifact? {
    if (!hasPipelineDecoder(target) || Files.size(binary) > MAX_INTERFACE_BYTES) return null
    val bytes = Files.newInputStream(binary).use { it.readNBytes(MAX_INTERFACE_BYTES + 1) }
    if (bytes.size > MAX_INTERFACE_BYTES) return null
    return when (target) {
        "spirv" -> compiledInterface(bytes, entry, stage)?.let(PipelineArtifact::Spirv)
        "dxil", "dxbc" -> directXInterface(bytes, stage)?.takeIf { it.dxil == (target == "dxil") }
            ?.let(PipelineArtifact::DirectX)
        else -> null
    }
}

/** Each build is checked against the explicit host ABI independently of other variants and targets. */
internal fun HostLayout.problem(link: String, buffer: String, artifact: PipelineArtifact): String? {
    val record = when (artifact) {
        is PipelineArtifact.Spirv -> artifact.module.record(buffer)
        is PipelineArtifact.DirectX -> null
    } ?: return null
    if (stride != null && stride.toLong() != record.stride) {
        return message("gpu.pipeline.host.stride", link, buffer, stride.toString(), record.stride.toString())
    }
    for ((path, expected) in offsets) {
        val actual = record.fieldOffset(path) ?: continue
        if (actual != expected) {
            return message("gpu.pipeline.host.offset", link, buffer, path, expected.toString(), actual.toString())
        }
    }
    return null
}

internal fun PipelineLink.problems(source: PipelineArtifact, consumer: PipelineArtifact): List<String> {
    if (source is PipelineArtifact.Spirv && consumer is PipelineArtifact.Spirv) {
        return problems(source.module, consumer.module)
    }
    if (written != null || source !is PipelineArtifact.DirectX || consumer !is PipelineArtifact.DirectX) return emptyList()
    return buildList {
        source.module.firstConflict(consumer.module)?.let { mismatch ->
            add(message(
                "gpu.pipeline.semantic", name, mismatch.semantic, mismatch.index.toString(), mismatch.required,
                producer.path, mismatch.provided ?: message("gpu.pipeline.semantic.missing"),
            ))
        }
        // Separate root parameters can legally reuse a register with disjoint shader visibility.
        if (!sharedRegisters) return@buildList
        source.module.descriptorConflict(consumer.module)?.let { mismatch ->
            add(message("gpu.pipeline.register", name, mismatch.address, mismatch.required, producer.path, mismatch.provided))
        }
    }
}
