package slanglsp.editor.rendergraph

import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.Region

internal enum class ImageIssue { DISCARD, ALIAS, RANGE, UNKNOWN }

internal data class Inspection(
    val resource: GpuResource,
    val region: Region,
    val request: ImageRequest,
    val partial: Boolean,
    val issue: ImageIssue?,
    val comparable: Boolean,
) {
    val width = maxOf(1L, resource.width shr request.mip.toInt())
    val height = maxOf(1L, resource.height shr request.mip.toInt())
}

/** A resource card describes its writer. An input port describes the actual pre-read view instead. */
internal class Inspections(graph: FrameGraph, versions: ResourceVersions) {
    val edges = graph.edges.mapNotNull { edge ->
        val data = (graph.nodes[edge.version] as? FrameNode.Resource)?.description ?: return@mapNotNull null
        if (data.width <= 0 || data.kind == "Buffer") return@mapNotNull null
        val access = edge.access
        val before = edge.from is NodeId.Version
        val event = edge.operation.event
        val region = access.region
        val request = ImageRequest(
            data.id, event, before, region.mip, region.layer, access.view, access.component,
        )
        val prior = if (before && edge.version.generation == 0) versions.reachingBefore(access, event) else emptyList()
        val issue = when {
            prior.any { it.writeAccess == null } -> ImageIssue.ALIAS
            prior.any { it.writeAccess?.evidence == "Discard" } -> ImageIssue.DISCARD
            access.mode == AccessMode.OTHER -> ImageIssue.UNKNOWN
            region.mip !in 0 until data.mips || region.layer !in 0 until maxOf(data.layers, data.depth) ->
                ImageIssue.RANGE
            (region.mips <= 0 && data.mips > 1) || (region.layers <= 0 && maxOf(data.layers, data.depth) > 1) ->
                ImageIssue.RANGE
            else -> null
        }
        val partial = !before && (access.partial || access.mode == AccessMode.MODIFY ||
            access.area == null && (access.mode == AccessMode.DESTINATION || access.evidence == "Clear"))
        val comparable = !before && versions.uniqueBefore(access, event)?.let {
            it.region == region && it.writeAccess != null && it.writeAccess.evidence != "Discard"
        } == true
        edge to Inspection(data, region, request, partial, issue, comparable)
    }.toMap()

    val cards = buildMap {
        for ((edge, inspection) in edges) {
            if (edge.to is NodeId.Version || edge.version.generation == 0) put(edge.version, inspection)
        }
    }

    fun selected(id: NodeId?, edge: FrameEdge?): Inspection? =
        if (edge != null) edges[edge] else (id as? NodeId.Version)?.let(cards::get)
}
