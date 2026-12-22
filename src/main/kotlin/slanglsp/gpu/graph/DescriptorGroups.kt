package slanglsp.gpu.graph

import slanglsp.renderdoc.DescriptorSlot

internal enum class GraphMode { SHADERS, FLOW, INPUTS, FULL }

internal data class GraphView(
    val mode: GraphMode = GraphMode.INPUTS,
    val expanded: Set<DescriptorKey> = emptySet(),
)

internal data class DescriptorKey(val pass: NodeId.Operation, val space: Int)

internal class DescriptorGroup(
    val id: DescriptorKey,
    val slots: List<DescriptorSlot>,
    val links: List<FrameEdge>,
    val expanded: Boolean,
    val top: Int,
    val uniforms: Map<Int, FrameNode.Resource>,
) {
    val pass = id.pass
    val space = id.space
    val accessed = slots.count { it.status == "accessed" }
    val inline = if (expanded) slots.take(6) else emptyList()
    val bySlot = links.groupBy { it.access.port.toInt() }
    val slotNumbers = slots.mapTo(hashSetOf()) { it.slot.toLong() }
    val bottom = rowTop(inline.size)

    fun rowTop(index: Int) = top + HEADER + index * ROW_HEIGHT

    fun slotAt(localY: Double): Int? {
        if (localY < rowTop(0) || localY >= bottom) return null
        return inline[(localY.toInt() - rowTop(0)) / ROW_HEIGHT].slot
    }

    fun anchor(slot: Long): Int {
        val row = inline.indexOfFirst { it.slot.toLong() == slot }
        return if (row < 0) top + HEADER / 2 else rowTop(row) + ROW_HEIGHT / 2
    }

    companion object {
        const val HEADER = 30
        const val ROW_HEIGHT = 26
    }
}

internal fun FrameGraph.descriptorGroups(node: FrameNode.Pass, view: GraphView): Map<Int, DescriptorGroup> {
    if (view.mode == GraphMode.FLOW || node.event.descriptors.isEmpty()) return emptyMap()
    val groups = mutableMapOf<Int, DescriptorGroup>()
    val links = (incoming[node.id].orEmpty() + outgoing[node.id].orEmpty()).filter { it.access.group >= 0 }
        .groupBy { it.access.group }
    for ((space, layout) in node.event.descriptors.groupBy { it.space }.toSortedMap()) {
        val accesses = links[space].orEmpty()
        if (view.mode == GraphMode.SHADERS && accesses.size <= 16) continue
        if (view.mode == GraphMode.INPUTS && accesses.isEmpty() && layout.all { it.status == "declared" }) continue
        val key = DescriptorKey(node.id, space)
        val observed = accesses.mapTo(hashSetOf()) { it.access.port.toInt() }
        val slots = layout.map { if (it.slot in observed) it.copy(status = "accessed") else it }
            .sortedWith(compareBy({ it.status != "accessed" }, { it.slot }))
        val top = groups.values.lastOrNull()?.let { it.bottom + 6 } ?: node.headerHeight
        val uniforms = mutableMapOf<Int, FrameNode.Resource>()
        for (edge in accesses) {
            if (edge.access.evidence != "InlineUniform") continue
            val resource = nodes[edge.from] as? FrameNode.Resource ?: continue
            if (resource.push != null) uniforms.putIfAbsent(edge.access.port.toInt(), resource)
        }
        groups[space] = DescriptorGroup(key, slots, accesses, key in view.expanded, top, uniforms)
    }
    return groups
}

/** Project only for routing. Captured edges, shader identities and resource histories stay intact. */
internal fun FrameGraph.project(view: GraphView, checkCanceled: () -> Unit = {}): FrameGraph {
    val cards = linkedMapOf<NodeId, FrameNode>()
    val routes = mutableListOf<FrameEdge>()
    for ((id, node) in nodes) {
        checkCanceled()
        if (node !is FrameNode.Pass) {
            if (node !is FrameNode.Resource || node.push == null || view.mode != GraphMode.FLOW) cards[id] = node
            continue
        }
        val reads = incoming[id].orEmpty()
        val groups = descriptorGroups(node, view)
        for (edge in reads) {
            if (edge.from !in cards) continue
            val group = groups[edge.access.group]?.takeIf { edge.access.port in it.slotNumbers }
            if (group == null) {
                routes.add(edge)
                continue
            }
            val input = cards[edge.from] as? FrameNode.Resource
            if (input?.push?.source == "InlineUniform") {
                // The binding opens the original analytical node in the inspector.
                cards.remove(edge.from)
                continue
            }
            if (input?.external == true && group.links.size > 16 && outgoing[edge.from]?.size == 1) {
                // Bindless external inputs remain inspectable through the paged set, not thousands of cards.
                cards.remove(edge.from)
                continue
            }
            routes.add(edge)
        }
        cards[id] = if (groups.isEmpty()) node else node.copy(groups = groups)
        routes.addAll(outgoing[id].orEmpty())
    }
    return FrameGraph(digest, cards, routes, preserved)
}
