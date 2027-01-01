package slanglsp.gpu.validation.source

import slanglsp.SlangBundle.message
import slanglsp.gpu.validation.PipelineLink

internal data class Binding(val group: String, val index: String, val member: String = "")

internal class SourceInterface(
    val metal: Boolean,
    val vertex: Boolean,
    val fields: Map<String, String>,
    val resources: Map<Binding, String>,
)

internal fun SourceInterface.problems(consumer: SourceInterface, link: PipelineLink): List<String> = buildList {
    if (link.written != null || link.read != null || metal != consumer.metal || !vertex || consumer.vertex) {
        return@buildList
    }
    for ((slot, required) in consumer.fields) {
        val provided = fields[slot]
        if (required == provided) continue
        if (metal) {
            add(message(
                "gpu.pipeline.semantic", link.name, "user($slot)", "", required, link.producer.path,
                provided ?: message("gpu.pipeline.semantic.missing"),
            ))
        } else {
            add(message(
                "gpu.pipeline.stage", link.name, slot, required, link.producer.path,
                provided ?: message("gpu.stage.interface.absent"),
            ))
        }
        break
    }

    // Metal has separate per-stage argument tables, each with independent resource namespaces.
    if (metal && !link.sharedRegisters) return@buildList
    for ((address, required) in consumer.resources) {
        val provided = resources[address] ?: continue
        if (provided == required) continue
        val slot = if (metal) {
            "${address.group}(${address.index})${address.member}"
        } else {
            "@group(${address.group}) @binding(${address.index})"
        }
        add(message("gpu.pipeline.register", link.name, slot, required, link.producer.path, provided))
        break
    }
}
