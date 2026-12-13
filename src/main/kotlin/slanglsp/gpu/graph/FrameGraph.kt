package slanglsp.gpu.graph

import slanglsp.gpu.Confidence
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

/** IDs are local to one capture. Generation zero denotes an unresolved input to a particular event. */
internal sealed interface NodeId {
    data class Operation(val event: Long) : NodeId
    data class Version(val resource: String, val generation: Int, val region: Region, val event: Long) : NodeId
}

internal enum class OperationKind { DRAW, COMPUTE, RAYS, COPY, RESOLVE, CLEAR, OTHER }

internal data class PassShader(val stage: String, val entry: String, val source: String?)

internal sealed interface FrameNode {
    val id: NodeId

    data class Pass(
        val event: FrameEvent,
        val kind: OperationKind,
        val shaders: List<PassShader>,
    ) : FrameNode {
        override val id = NodeId.Operation(event.id)
        val transfer get() = kind == OperationKind.COPY || kind == OperationKind.RESOLVE
    }

    data class Resource(override val id: NodeId.Version, val description: GpuResource?) : FrameNode {
        val external get() = id.generation == 0
    }
}

/** Null confidence denotes an observed local access, never a verified dependency. */
internal data class FrameEdge(
    val from: NodeId,
    val to: NodeId,
    val access: ResourceAccess,
    val confidence: Confidence? = null,
)

internal class FrameGraph(
    val digest: String,
    val nodes: Map<NodeId, FrameNode>,
    val edges: List<FrameEdge>,
) {
    val incoming = edges.groupBy { it.to }
    val outgoing = edges.groupBy { it.from }

    /** Walk each direction separately: a common ancestor does not make sibling branches dependencies. */
    fun trace(selected: NodeId, edge: FrameEdge? = null): Set<FrameEdge> {
        val result = hashSetOf<FrameEdge>()
        if (edge != null) result.add(edge)
        fun walk(root: NodeId, upstream: Boolean) {
            val index = if (upstream) incoming else outgoing
            val queue = ArrayDeque<NodeId>()
            val seen = hashSetOf<NodeId>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (!seen.add(current)) continue
                for (link in index[current].orEmpty()) {
                    result.add(link)
                    queue.add(if (upstream) link.from else link.to)
                }
            }
        }
        walk(edge?.from ?: selected, true)
        walk(edge?.to ?: selected, false)
        return result
    }
}
