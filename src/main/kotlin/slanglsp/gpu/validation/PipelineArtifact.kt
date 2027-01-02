package slanglsp.gpu.validation

import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.build.targets.shaderOutput
import slanglsp.gpu.validation.buffers.BufferRecord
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

/** Validator products can establish linkage between like sources, but are not emitted buffer layouts. */
internal sealed interface PipelineArtifact {
    class Spirv(val module: CompiledInterface, val validatorProduct: Boolean = false) : PipelineArtifact
    class DirectX(
        val module: DirectXInterface,
        val layouts: DirectXBufferLayouts? = null,
        val validatorProduct: Boolean = false,
    ) : PipelineArtifact
    class Buffers(val layouts: DirectXBufferLayouts) : PipelineArtifact
    class Cpp(val records: Map<String, BufferRecord>) : PipelineArtifact
    class Source(val module: SourceInterface) : PipelineArtifact
}

internal fun PipelineArtifact.estimatedBytes(): Long = when (this) {
    is PipelineArtifact.Spirv -> module.estimatedBytes
    is PipelineArtifact.DirectX -> 512L * (module.fields.size + module.descriptors.size) + (layouts?.estimatedBytes ?: 0L)
    is PipelineArtifact.Buffers -> layouts.estimatedBytes
    is PipelineArtifact.Cpp -> records.values.toSet().sumOf { it.estimatedBytes }
    is PipelineArtifact.Source -> 512L * (module.fields.size + module.resources.size)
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
    validatorProduct: Boolean = false,
    onBinary: ((ByteArray) -> Unit)? = null,
): PipelineArtifact? {
    if (!hasPipelineDecoder(target) || Files.size(binary) > MAX_INTERFACE_BYTES) return null
    if (target == "cpp") return records?.let(::cppBufferRecords)?.takeIf { it.isNotEmpty() }?.let(PipelineArtifact::Cpp)
    val bytes = Files.newInputStream(binary).use { it.readNBytes(MAX_INTERFACE_BYTES + 1) }
    if (bytes.size > MAX_INTERFACE_BYTES) return null
    onBinary?.invoke(bytes)
    return when (target) {
        "spirv" -> compiledInterface(bytes, entry, stage)?.let { PipelineArtifact.Spirv(it, validatorProduct) }
        "dxil", "dxbc" -> directXInterface(bytes, stage)?.takeIf { it.dxil == (target == "dxil") }
            ?.let { PipelineArtifact.DirectX(it, layouts, validatorProduct) } ?: layouts?.let(PipelineArtifact::Buffers)
        "wgsl", "metal" -> sourceInterface(bytes, target, entry, stage)?.let(PipelineArtifact::Source)
        else -> null
    }
}

internal fun PipelineArtifact.record(name: String): BufferRecord? = when (this) {
    is PipelineArtifact.DirectX -> if (validatorProduct) null else layouts?.record(name)
    is PipelineArtifact.Buffers -> layouts.record(name)
    is PipelineArtifact.Spirv -> if (validatorProduct) null else module.record(name)
    is PipelineArtifact.Cpp -> records[name]
    is PipelineArtifact.Source -> null
}

internal fun PipelineLink.problems(source: PipelineArtifact, consumer: PipelineArtifact): List<String> {
    if (source is PipelineArtifact.Spirv && consumer is PipelineArtifact.Spirv) {
        if (source.validatorProduct != consumer.validatorProduct) return emptyList()
        return problems(source.module, consumer.module)
    }
    if (source is PipelineArtifact.Source && consumer is PipelineArtifact.Source) {
        return source.module.problems(consumer.module, this)
    }
    if (source !is PipelineArtifact.DirectX || consumer !is PipelineArtifact.DirectX) return emptyList()
    if (source.validatorProduct != consumer.validatorProduct) return emptyList()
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
