package slanglsp.gpu.graph

import slanglsp.gpu.Confidence
import slanglsp.gpu.ResourceVersion
import slanglsp.gpu.ResourceVersions
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.ResourceAccess

private fun FrameEvent.operation(): OperationKind? = when {
    "DispatchRay" in flags -> OperationKind.RAYS
    "Dispatch" in flags -> OperationKind.COMPUTE
    "Drawcall" in flags || "MeshDispatch" in flags -> OperationKind.DRAW
    "Resolve" in flags -> OperationKind.RESOLVE
    "Copy" in flags || accesses.any { it.mode == AccessMode.DESTINATION } -> OperationKind.COPY
    "Clear" in flags || accesses.any { it.evidence == "Clear" } -> OperationKind.CLEAR
    accesses.any { it.mode != AccessMode.BARRIER && it.mode != AccessMode.INVALIDATE } -> OperationKind.OTHER
    else -> null
}

private fun ResourceVersion.id() = NodeId.Version(resource, generation, region, event)

/** Construct a bipartite DAG. An operation reads prior versions before publishing its own writes. */
internal fun frameGraph(
    versions: ResourceVersions,
    probable: Boolean = true,
    checkCanceled: () -> Unit = {},
): FrameGraph {
    val frame = versions.capture.analysis
    val inventory = frame.resources.associateBy { it.id }
    val nodes = linkedMapOf<NodeId, FrameNode>()
    val edges = mutableListOf<FrameEdge>()
    val inputs = versions.connections.groupBy { it.consumer.event to it.consumer.access }
    val cursors = hashMapOf<String, Int>()
    val clears = hashSetOf<NodeId.Version>()

    fun external(pass: NodeId.Operation, access: ResourceAccess) {
        val id = NodeId.Version(access.resource, 0, access.region, pass.event)
        nodes.putIfAbsent(id, FrameNode.Resource(id, inventory[id.resource]))
        edges.add(FrameEdge(id, pass, access))
    }

    for (event in frame.events) {
        checkCanceled()
        val kind = event.operation() ?: continue
        val shaders = event.shaders.mapNotNull { key ->
            val shader = frame.shaders[key] ?: return@mapNotNull null
            val match = versions.matches[key]?.takeIf { it.current && it.confidence == Confidence.VERIFIED }
            PassShader(shader.stage, shader.sourceEntry.ifBlank { shader.entry }, match?.source)
        }
        val pass = FrameNode.Pass(event, kind, shaders)
        for (access in event.accesses) {
            when (access.mode) {
                AccessMode.READ, AccessMode.MODIFY -> {
                    val start = edges.size
                    for (edge in inputs[event.id to access].orEmpty()) {
                        if (!edge.current || edge.confidence == Confidence.UNKNOWN) continue
                        if (!probable && edge.confidence == Confidence.PROBABLE) continue
                        val id = edge.version.id()
                        if (id in nodes) edges.add(FrameEdge(id, pass.id, access, edge.confidence))
                    }
                    if (edges.size == start) {
                        val prior = if (clears.isEmpty()) null else versions.reachingBefore(access, event.id).singleOrNull()
                        if (probable && prior != null && prior.id() in clears) {
                            edges.add(FrameEdge(prior.id(), pass.id, access, Confidence.PROBABLE))
                        } else {
                            external(pass.id, access)
                        }
                    }
                }
                AccessMode.SOURCE -> {
                    val previous = versions.reachingBefore(access, event.id).singleOrNull()?.id()
                    if (probable && previous != null && previous in nodes) {
                        edges.add(FrameEdge(previous, pass.id, access, Confidence.PROBABLE))
                    } else {
                        external(pass.id, access)
                    }
                }
                AccessMode.OTHER -> if (access.evidence != "Unbound" && access.evidence != "ColorTarget") {
                    external(pass.id, access)
                }
                else -> Unit
            }
        }
        nodes[pass.id] = pass
        for (access in event.accesses) {
            when (access.mode) {
                AccessMode.WRITE, AccessMode.MODIFY, AccessMode.DESTINATION -> Unit
                AccessMode.INVALIDATE -> if (access.evidence != "Clear") continue
                else -> continue
            }
            val history = versions.versions(access.resource)
            var index = cursors[access.resource] ?: 0
            // Skip discards and implicit alias invalidations, including those at the same event.
            while (index < history.size && history[index].writeAccess !== access) index++
            val version = history.getOrNull(index)?.takeIf { it.event == event.id } ?: continue
            cursors[access.resource] = index + 1
            val id = version.id()
            nodes[id] = FrameNode.Resource(id, inventory[id.resource])
            if (access.evidence == "Clear") clears.add(id)
            edges.add(FrameEdge(pass.id, id, access))
        }
    }
    // A write shared by readers of different confidence stays neutral.
    val readers = edges.filter { it.from is NodeId.Version }.groupBy { it.from }
    val result = edges.map { edge ->
        if (edge.from !is NodeId.Operation) return@map edge
        val level = readers[edge.to].orEmpty().map { it.confidence }.distinct().singleOrNull()
        if (level != null) edge.copy(confidence = level) else edge
    }
    return FrameGraph(versions.capture.sha256, nodes, result)
}
