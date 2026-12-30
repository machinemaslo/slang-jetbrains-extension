package slanglsp.gpu.validation.spirv

import slanglsp.SlangBundle.message
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.buffers.description
import slanglsp.gpu.validation.descriptors.descriptorType
import slanglsp.gpu.validation.interfaces.firstConflict
import slanglsp.gpu.validation.shaderType

internal fun PipelineLink.problems(source: CompiledInterface, target: CompiledInterface): List<String> = buildList {
    if (written != null && read != null) {
        val writer = source.record(written) ?: return@buildList
        val reader = target.record(read) ?: return@buildList
        val difference = writer.difference(reader) ?: return@buildList
        add(message("gpu.pipeline.buffer", name, producer.path, written, read, difference.description()))
        return@buildList
    }
    if (source.stage != "Vertex" || target.stage != "Pixel") return@buildList
    val input = target.inputs.firstConflict(source.outputs)
    if (input != null) {
        val output = source.outputs[input.slot]
        add(message(
            "gpu.pipeline.stage", name, input.slot.toString(), shaderType(input.type, input.components), producer.path,
            output?.let { shaderType(it.type, it.components) } ?: message("gpu.stage.interface.absent"),
        ))
    }
    val vertex = source.descriptors
    val fragment = target.descriptors
    for (address in (if (vertex.size < fragment.size) vertex else fragment).keys) {
        val provided = vertex[address]?.descriptorType() ?: continue
        val required = fragment[address]?.descriptorType() ?: continue
        if (provided != required) add(message(
            "gpu.pipeline.binding", name, address.set.toString(), address.binding.toString(),
            producer.path, provided, required,
        ))
    }
}
