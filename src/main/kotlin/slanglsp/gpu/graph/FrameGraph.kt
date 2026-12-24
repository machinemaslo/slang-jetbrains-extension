package slanglsp.gpu.graph

import slanglsp.gpu.model.Confidence
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.PushBlock
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.Signature

/** IDs are local to one capture. Generation zero denotes an unresolved input to a particular event. */
internal sealed interface NodeId {
    data class Operation(val event: Long) : NodeId
    data class Version(val resource: String, val generation: Int, val region: Region, val event: Long) : NodeId
}

internal enum class OperationKind { DRAW, COMPUTE, RAYS, COPY, RESOLVE, CLEAR, OTHER }

internal const val CARD_HEADER = 32
internal const val STAGE_STEP = 22
private const val SHADER_HEADER = 48

internal data class PassShader(
    val key: String,
    val stage: String,
    val entry: String,
    val source: String?,
    val inputs: List<Signature> = emptyList(),
)

internal sealed interface FrameNode {
    val id: NodeId

    data class Pass(
        val event: FrameEvent,
        val kind: OperationKind,
        val shaders: List<PassShader>,
        val groups: Map<Int, DescriptorGroup> = emptyMap(),
    ) : FrameNode {
        override val id = NodeId.Operation(event.id)
        val transfer get() = kind == OperationKind.COPY || kind == OperationKind.RESOLVE || kind == OperationKind.CLEAR
        val stageRows = minOf(3, shaders.size)
        val samplers = event.descriptors.filter { it.sampler.isNotBlank() }.take(3)
        val headerHeight = when {
            stageRows > 0 -> SHADER_HEADER + 16 + (stageRows + samplers.size) * STAGE_STEP
            transfer -> CARD_HEADER + 56
            else -> CARD_HEADER
        }

        fun stageCenter(index: Int) = SHADER_HEADER + 8 + STAGE_STEP / 2 + index * STAGE_STEP

        fun group(edge: FrameEdge) = groups[edge.access.group]?.takeIf { edge.access.port in it.slotNumbers }
    }

    data class Resource(
        override val id: NodeId.Version,
        val description: GpuResource?,
        val push: PushBlock? = null,
    ) : FrameNode {
        val external get() = id.generation == 0 && push == null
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
    /** Layout-only links from a previous slice to a partial clear. Never shader reads. */
    val preserved: List<FrameEdge> = emptyList(),
) {
    val incoming = edges.groupBy { it.to }
    val outgoing = edges.groupBy { it.from }
    val previous = mutableMapOf<NodeId.Version, NodeId.Version>()
    val next = mutableMapOf<NodeId.Version, NodeId.Version>()

    init {
        val last = hashMapOf<String, NodeId.Version>()
        for (id in nodes.keys) {
            if (id !is NodeId.Version || id.generation == 0) continue
            val prior = last.put(id.resource, id) ?: continue
            previous[id] = prior
            next[prior] = id
        }
    }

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
