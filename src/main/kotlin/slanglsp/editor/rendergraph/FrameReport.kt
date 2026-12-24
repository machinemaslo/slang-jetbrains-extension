package slanglsp.editor.rendergraph

import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.operation
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.GpuResource

internal data class Interval(val resource: GpuResource, val first: Long, val last: Long)

/** Counts identities rather than versions. Intervals are observations, not allocator lifetimes. */
internal class FrameMemory(frame: FrameAnalysis) {
    private val bounds = buildMap<String, LongRange> {
        for ((id, _, accesses) in frame.events) {
            for ((resource, mode) in accesses) {
                if (mode == AccessMode.BARRIER) continue
                put(resource, (get(resource)?.first ?: id)..id)
            }
        }
    }
    val intervals = frame.resources.distinctBy { it.id }.mapNotNull { data ->
        if (data.kind != "Buffer" && data.width <= 0) return@mapNotNull null
        val range = bounds[data.id] ?: return@mapNotNull null
        Interval(data, range.first, range.last)
    }.sortedBy { it.first }
    val end = maxOf(1L, frame.events.lastOrNull()?.id ?: 0L)
    val logical = intervals.sumOf { it.resource.size }
    private val allocations = intervals.flatMap { it.resource.allocations }.toSet()
    val knownBytes = frame.resources.filter { it.kind == "Memory" && it.id in allocations }
        .distinctBy { it.id }.sumOf { it.size }
}

/** Prepared once per frame on the background dispatcher, shared by the frame tabs. */
internal class FrameReport(frame: FrameAnalysis, graph: FrameGraph) {
    val memory = FrameMemory(frame)
    val versions = graph.nodes.keys.filterIsInstance<NodeId.Version>().sortedBy { it.event }.groupBy { it.resource }
    private val counts = frame.events.groupingBy { it.operation() }.eachCount()
    val draws = counts[OperationKind.DRAW] ?: 0
    val dispatches = counts[OperationKind.COMPUTE] ?: 0
    val rays = counts[OperationKind.RAYS] ?: 0
}
