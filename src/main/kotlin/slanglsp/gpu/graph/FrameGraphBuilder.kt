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

private fun ResourceVersion.retainsOutside(access: ResourceAccess): Boolean {
    val prior = writeAccess ?: return false
    if (access.area == null || !access.partial || access.region != region) return false
    return when (prior.evidence) {
        "Clear" -> prior.area != null && prior.aspect == access.aspect
        "ColorTarget" -> access.aspect == "color"
        "DepthStencilTarget" -> access.aspect == "depth"
        "CopyDst", "ResolveDst" -> prior.area != null
        else -> false
    }
}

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
    val preserved = mutableListOf<FrameEdge>()
    val inputs = versions.connections.groupBy { it.consumer.event to it.consumer.access }
    val cursors = hashMapOf<String, Int>()
    val clears = hashSetOf<NodeId.Version>()
    val composites = hashMapOf<String, NodeId.Version>()

    // The preview after a rectangular clear includes the retained pixels. A later reader sees
    // this composite slice, even if the shader-level analysis tracks several contributing writes.
    fun composite(access: ResourceAccess, event: Long): NodeId.Version? {
        if (!probable) return null
        val latest = composites[access.resource] ?: return null
        val next = versions.versions(access.resource).getOrNull(latest.generation)
        if (next != null && next.event < event) {
            composites.remove(access.resource)
            return null
        }
        return latest.takeIf { it.region == access.region }
    }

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
            PassShader(key, shader.stage, shader.sourceEntry.ifBlank { shader.entry }, match?.source, shader.inputs)
        }
        val pass = FrameNode.Pass(event, kind, shaders)
        // Inline data is scoped to the event, never part of resource version or allocation history.
        for ((index, block) in event.push.withIndex()) {
            val access = ResourceAccess(
                "push:$index", AccessMode.READ, block.source, shader = block.shader,
                space = block.space, slot = block.slot, groupIndex = block.groupIndex,
                portIndex = block.portIndex, address = block.address,
            )
            val id = NodeId.Version(access.resource, 0, access.region, event.id)
            nodes[id] = FrameNode.Resource(id, null, block)
            edges.add(FrameEdge(id, pass.id, access))
        }
        for (access in event.accesses) {
            when (access.mode) {
                AccessMode.READ, AccessMode.MODIFY -> {
                    val composite = composite(access, event.id)
                    if (composite != null) {
                        edges.add(FrameEdge(composite, pass.id, access, Confidence.PROBABLE))
                        continue
                    }
                    val start = edges.size
                    for ((_, version, _, confidence, current) in inputs[event.id to access].orEmpty()) {
                        if (!current || confidence == Confidence.UNKNOWN) continue
                        if (!probable && confidence == Confidence.PROBABLE) continue
                        val id = version.id()
                        if (id in nodes) edges.add(FrameEdge(id, pass.id, access, confidence))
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
                    val previous = composite(access, event.id) ?: versions.reachingBefore(access, event.id).singleOrNull()?.id()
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
            if (access.evidence == "Clear") {
                clears.add(id)
                // Only a known rectangle inside the same attachment can retain earlier pixels.
                // The immediately preceding version must be visible (no discard or alias in between).
                val prior = history.getOrNull(index - 1)
                if (!versions.capture.degraded && event.command == "vkCmdClearAttachments" &&
                    prior != null && prior.event < event.id && prior.id() in nodes && prior.retainsOutside(access)
                ) {
                    preserved.add(FrameEdge(prior.id(), pass.id, access))
                    composites[id.resource] = id
                }
            }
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
    return FrameGraph(versions.capture.sha256, nodes, result, preserved)
}
