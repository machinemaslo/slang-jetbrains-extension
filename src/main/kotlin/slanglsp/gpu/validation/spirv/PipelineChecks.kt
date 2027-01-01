package slanglsp.gpu.validation.spirv

import com.intellij.openapi.progress.ProgressManager
import slanglsp.SlangBundle.message
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.bufferProblems
import slanglsp.gpu.validation.descriptors.descriptorType
import slanglsp.gpu.validation.shaderType
import slanglsp.renderdoc.BufferField

internal class PushConstants(val name: String, fields: List<BufferField>) {
    private val byOffset = fields.associateBy { it.offset }
    private val byName = fields.associateBy { it.name }

    // Stages may have independent ranges. Only compare common named fields at occupied offsets.
    fun conflict(fragment: PushConstants): Pair<BufferField, BufferField>? {
        if (name != fragment.name) return null
        for ((offset, input) in fragment.byOffset) {
            val output = byOffset[offset] ?: continue
            if (input.name !in byName || output.name !in fragment.byName) continue
            if (input.name != output.name || input.scalar != output.scalar || input.columns != output.columns) {
                return output to input
            }
        }
        return null
    }
}

private fun BufferField.declaration() = "${shaderType(scalar, columns)} $name"

internal fun PipelineLink.problems(source: CompiledInterface, target: CompiledInterface): List<String> = buildList {
    if (written != null && read != null) {
        addAll(bufferProblems(source.record(written), target.record(read)))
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
    // The pipeline layout can provide enough descriptors for both lengths.
    for (address in (if (vertex.size < fragment.size) vertex else fragment).keys) {
        ProgressManager.checkCanceled()
        val provided = vertex[address]?.descriptorType() ?: continue
        val required = fragment[address]?.descriptorType() ?: continue
        if (provided != required) add(message(
            "gpu.pipeline.binding", name, address.set.toString(), address.binding.toString(),
            producer.path, provided, required,
        ))
    }
    val push = source.pushConstants ?: return@buildList
    val (from, to) = push.conflict(target.pushConstants ?: return@buildList) ?: return@buildList
    add(message(
        "gpu.pipeline.pushConstant", name, push.name, from.offset.toString(), producer.path,
        from.declaration(), to.declaration(),
    ))
}
