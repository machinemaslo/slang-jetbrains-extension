package slanglsp.gpu.validation

import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.build.targets.shaderOutput
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.buffers.description
import slanglsp.gpu.validation.cpu.cppBufferRecords
import slanglsp.gpu.validation.directx.DirectXBufferLayouts
import slanglsp.gpu.validation.directx.DirectXInterface
import slanglsp.gpu.validation.directx.descriptorConflict
import slanglsp.gpu.validation.directx.directXInterface
import slanglsp.gpu.validation.directx.firstConflict
import slanglsp.gpu.validation.source.SourceInterface
import slanglsp.gpu.validation.source.problems
import slanglsp.gpu.validation.source.sourceInterface
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.gpu.validation.spirv.compiledInterface
import slanglsp.gpu.validation.spirv.problems

internal const val MAX_INTERFACE_BYTES = 4 * 1024 * 1024

/** Generated source describes its declarations only. Binary and source evidence never cross-match. */
internal sealed interface PipelineArtifact {
    class Spirv(val module: CompiledInterface) : PipelineArtifact
    class DirectX(val module: DirectXInterface, val layouts: DirectXBufferLayouts? = null) : PipelineArtifact
    class Buffers(val layouts: DirectXBufferLayouts) : PipelineArtifact
    class Cpp(val records: Map<String, BufferRecord>) : PipelineArtifact
    class Source(val module: SourceInterface) : PipelineArtifact
}

internal fun hasPipelineDecoder(target: String) = when (shaderOutput(target)?.id) {
    "spirv", "spirv-asm", "dxil", "dxil-asm", "dxbc", "metal", "wgsl", "cpp" -> true
    else -> false
}

internal fun readPipelineArtifact(
    binary: Path,
    target: String,
    entry: String,
    stage: String,
    layouts: DirectXBufferLayouts? = null,
    records: String? = null,
): PipelineArtifact? {
    if (!hasPipelineDecoder(target) || Files.size(binary) > MAX_INTERFACE_BYTES) return null
    if (target == "cpp") return records?.let(::cppBufferRecords)?.takeIf { it.isNotEmpty() }?.let(PipelineArtifact::Cpp)
    val bytes = Files.newInputStream(binary).use { it.readNBytes(MAX_INTERFACE_BYTES + 1) }
    if (bytes.size > MAX_INTERFACE_BYTES) return null
    return when (target) {
        "spirv" -> compiledInterface(bytes, entry, stage)?.let(PipelineArtifact::Spirv)
        "dxil", "dxbc" -> directXInterface(bytes, stage)?.takeIf { it.dxil == (target == "dxil") }
            ?.let { PipelineArtifact.DirectX(it, layouts) } ?: layouts?.let(PipelineArtifact::Buffers)
        "wgsl", "metal" -> sourceInterface(bytes, target, entry, stage)?.let(PipelineArtifact::Source)
        else -> null
    }
}

private fun PipelineArtifact.directXLayouts() = when (this) {
    is PipelineArtifact.DirectX -> layouts
    is PipelineArtifact.Buffers -> layouts
    else -> null
}

internal fun PipelineLink.bufferProblems(writer: BufferRecord?, reader: BufferRecord?): List<String> {
    if (writer == null || reader == null) return emptyList()
    val difference = writer.difference(reader) ?: return emptyList()
    return listOf(message("gpu.pipeline.buffer", name, producer.path, written, read, difference.description()))
}

/** Each build is checked against the explicit host ABI independently of other variants and targets. */
internal fun HostLayout.problem(link: String, buffer: String, artifact: PipelineArtifact): String? {
    val dx = artifact.directXLayouts()
    val record = when (artifact) {
        is PipelineArtifact.Spirv -> artifact.module.record(buffer)
        is PipelineArtifact.Cpp -> artifact.records[buffer]
        else -> dx?.record(buffer)
    }
    val constants = dx?.constantOffsets(buffer)
    if (record == null && constants == null) return null
    if (record != null && stride != null && stride.toLong() != record.stride) {
        return message("gpu.pipeline.host.stride", link, buffer, stride.toString(), record.stride.toString())
    }
    for ((path, expected) in offsets) {
        val actual = record?.fieldOffset(path) ?: constants?.get(path) ?: continue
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
    if (source is PipelineArtifact.Source && consumer is PipelineArtifact.Source) {
        return source.module.problems(consumer.module, this)
    }
    if (written != null && read != null) {
        if (source is PipelineArtifact.Cpp && consumer is PipelineArtifact.Cpp) {
            return bufferProblems(source.records[written], consumer.records[read])
        }
        return bufferProblems(source.directXLayouts()?.record(written), consumer.directXLayouts()?.record(read))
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
