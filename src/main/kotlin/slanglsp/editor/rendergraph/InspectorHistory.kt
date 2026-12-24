package slanglsp.editor.rendergraph

import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.entryName
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.ResourceAccess

internal data class InspectorRow(val text: String, val jump: SourceJump? = null, val event: Long? = null, val title: String = "")

internal class InspectorHistory(private val graph: FrameGraph, private val fragment: RuntimeFragment) {
    internal fun rows(id: NodeId, edge: FrameEdge?): List<InspectorRow> = buildList {
        val node = graph.nodes.getValue(id)
        val adjacent = graph.incoming[id].orEmpty() + graph.outgoing[id].orEmpty()
        if (edge != null) {
            val event = edge.operation.event
            add(InspectorRow("${confidenceLabel(edge.confidence)}  ·  #$event  ·  ${edge.access.details()}"))
        }
        when (node) {
            is FrameNode.Pass -> {
                val event = node.event
                val type = message("graph.${node.kind}")
                add(InspectorRow("#${event.id}  ·  $type  ${event.pipeline}  ${event.renderPass}"))
                for (key in event.shaders) {
                    val shader = fragment.frame.shaders[key] ?: continue
                    val jump = fragment.entryJump(key)
                    val label = "${stageName(shader.stage)}  ·  ${shader.entryName}"
                    add(InspectorRow(jump?.let { "↗  ${it.label}" } ?: label, jump))
                }
                val byAccess = adjacent.groupBy { it.access }
                for (access in event.accesses) add(accessRow(event.id, access, byAccess[access].orEmpty()))
            }
            is FrameNode.Resource -> {
                val version = node.id
                val events = fragment.events[version.resource].orEmpty()
                val byEvent = adjacent.groupBy { it.operation.event }
                val last = byEvent.keys.maxOrNull() ?: version.event
                val range = "#${version.event}–#$last"
                val generation = if (node.external) message("graph.external") else "v${version.generation}"
                val description = node.description
                val info = "${description?.name.orEmpty()}  ${description?.format.orEmpty()}"
                add(InspectorRow("${version.resource}  ·  $generation  ·  $info  $range"))
                for ((eventId, _, accesses) in events) {
                    if (eventId < version.event) continue
                    if (eventId > last) break
                    val local = byEvent[eventId].orEmpty().groupBy { it.access }
                    for (access in accesses) {
                        if (access.resource != version.resource) continue
                        if (access !in local && access.mode != AccessMode.BARRIER) continue
                        add(accessRow(eventId, access, local[access].orEmpty()))
                    }
                }
            }
        }
    }

    private fun accessRow(event: Long, access: ResourceAccess, edges: List<FrameEdge>): InspectorRow {
        val site = fragment.declarations[access]
        val jump = site?.let { SourceJump(it.path, it.fact.offset, "#$event  ${it.fact.name}  ·  ${it.path}") }
        val title = listOfNotNull(site?.fact?.name, access.mode.name, access.evidence).joinToString(" · ")
        val level = edges.map { it.confidence }.distinct().singleOrNull()
        return InspectorRow("#$event  ·  ${access.details()}  ·  ${confidenceLabel(level)}", jump, event, title)
    }
}

private fun ResourceAccess.details() = buildList {
    add(listOf(mode.name, evidence).filter { it.isNotBlank() }.joinToString("  "))
    add(resource)
    if (view.isNotEmpty()) add(view)
    bindingLabel().takeIf { it.isNotBlank() }?.let { add(it) }
    if (region.mips > 0 && region.layers > 0) add(message("graph.slice", region.mip, region.layer))
    if (region.size > 0) add("${region.offset} + ${region.size} B")
    if (stride > 0) add(message("graph.stride", stride))
}.joinToString("  ·  ")
