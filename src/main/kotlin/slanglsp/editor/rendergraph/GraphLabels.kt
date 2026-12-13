package slanglsp.editor.rendergraph

import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.PassShader
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess

internal val PassShader.displayName: String
    get() = source?.substringAfterLast('/')?.substringAfterLast('\\')?.removeSuffix(".slang") ?: entry

private val stageSuffix = Regex(
    """\.(vert|frag|comp|geom|mesh|task|vs|ps|cs|rgen|rmiss|rchit)$""", RegexOption.IGNORE_CASE,
)
private val rgba = Regex("""^R(\d+)G\1B\1A\1_(.+)$""")

internal fun GpuResource.compactFormat(): String {
    val match = rgba.matchEntire(format) ?: return format.replace('_', ' ')
    return "RGBA${match.groupValues[1]} ${match.groupValues[2]}"
}

internal fun ResourceAccess.bindingLabel(): String = when {
    space >= 0 && slot >= 0 -> message("gpu.binding", space, slot)
    evidence == "ColorTarget" && slot >= 0 -> "SV_Target$slot"
    else -> ""
}

internal val FrameEdge.operation get() = from as? NodeId.Operation ?: to as NodeId.Operation
internal val FrameEdge.version get() = from as? NodeId.Version ?: to as NodeId.Version

internal class GraphLabels(graph: FrameGraph, private val fragment: RuntimeFragment) {
    val names = graph.nodes.mapValues { (id, node) ->
        when (node) {
            is FrameNode.Pass -> {
                val shader = node.shaders.lastOrNull { it.stage == "Pixel" || it.stage == "Fragment" }
                    ?: node.shaders.firstOrNull()
                val name = shader?.displayName?.replace(stageSuffix, "").orEmpty()
                if (name.isBlank() || name == "main") message("graph.${node.kind}")
                else name.replaceFirstChar { it.titlecase() }
            }
            is FrameNode.Resource -> {
                val writer = graph.incoming[id]?.firstOrNull()?.access
                val declaration = writer?.let { fragment.declarations[it]?.fact?.name }
                val reader = graph.outgoing[id]?.firstNotNullOfOrNull { fragment.declarations[it.access]?.fact?.name }
                val named = node.description?.name?.takeUnless {
                    it.isBlank() || it == node.id.resource || it.endsWith(" ${node.id.resource.substringAfterLast(':')}")
                }
                declaration ?: named ?: reader ?: when {
                    writer?.evidence == "ColorTarget" && writer.slot >= 0 -> message("graph.color", writer.slot)
                    else -> node.type()
                }
            }
        }
    }

    fun port(link: FrameEdge) = fragment.declarations[link.access]?.fact?.name ?: names.getValue(link.version)

    fun tooltip(link: FrameEdge): String {
        val name = names.getValue(link.version)
        val pass = "#${link.operation.event} ${names.getValue(link.operation)}"
        val direction = if (link.from is NodeId.Operation) "$pass → $name" else "$name → $pass"
        return listOf(
            direction, port(link).takeUnless { it == name }.orEmpty(), link.access.bindingLabel(),
            link.access.evidence, confidenceLabel(link.confidence),
        ).filter { it.isNotBlank() }.joinToString("  ·  ")
    }
}

internal fun FrameNode.Resource.type() = when (description?.kind) {
    "Buffer" -> message("graph.buffer")
    "Texture" -> message("graph.texture")
    else -> description?.kind?.ifBlank { null } ?: message("graph.resource")
}
