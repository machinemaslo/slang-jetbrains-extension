package slanglsp.gpu.graph

import slanglsp.gpu.Confidence

internal data class Box(val x: Int, val y: Int, val width: Int, val height: Int, val portY: Int) {
    val right get() = x + width
    val bottom get() = y + height
    val centerY get() = y + height / 2
}

internal data class GraphLayout(
    val boxes: Map<NodeId, Box>,
    val routes: List<Route>,
    val width: Int,
    val height: Int,
)

private const val MARGIN = 32
internal const val PORT_STEP = 40
private const val PASS_WIDTH = 288
private const val RESOURCE_WIDTH = 222

private data class CardSize(val width: Int, val above: Int, val below: Int)

private fun FrameGraph.measure(id: NodeId): CardSize {
    val count = maxOf(incoming[id].orEmpty().size, outgoing[id].orEmpty().size)
    val pass = nodes[id] as? FrameNode.Pass
    if (pass == null) {
        val half = maxOf(54, 14 + count * 10)
        return CardSize(RESOURCE_WIDTH, half, half)
    }
    if (pass.transfer && count <= 1) return CardSize(PASS_WIDTH, 56, 56)
    val header = 48 + minOf(3, pass.shaders.size) * 22
    return if (count == 0) CardSize(PASS_WIDTH, header / 2, header / 2 + 8)
    else CardSize(PASS_WIDTH, header + 38, 29 + PORT_STEP * (count - 1))
}

/** FrameGraphBuilder emits topological order: external inputs, operation, written versions. */
internal fun layout(graph: FrameGraph, checkCanceled: () -> Unit = {}): GraphLayout {
    val boxes = linkedMapOf<NodeId, Box>()
    val routes = mutableListOf<Route>()
    val visited = hashSetOf<NodeId>()
    val rank = hashMapOf<NodeId, Int>()
    for (id in graph.nodes.keys) {
        val parents = graph.incoming[id].orEmpty()
        rank[id] = parents.maxOfOrNull { rank.getValue(it.from) + 1 } ?: if (id is NodeId.Operation) 0 else -1
    }
    var top = MARGIN
    for (root in graph.nodes.keys) {
        if (!visited.add(root)) continue
        val component = mutableListOf(root)
        var index = 0
        while (index < component.size) {
            checkCanceled()
            val id = component[index++]
            for (edge in graph.incoming[id].orEmpty()) if (visited.add(edge.from)) component.add(edge.from)
            for (edge in graph.outgoing[id].orEmpty()) if (visited.add(edge.to)) component.add(edge.to)
            if (id is NodeId.Version && id.generation == 0) {
                rank[id] = graph.outgoing.getValue(id).minOf { rank.getValue(it.to) } - 1
            }
        }
        val spine = graph.spine(component, rank)
        val columns = java.util.TreeMap(component.groupBy { rank.getValue(it) })
        val rows = hashMapOf<NodeId, Int>()
        repeat(4) { sweep ->
            val forward = sweep % 2 == 0
            val neighbors = if (forward) graph.incoming else graph.outgoing
            val groups = if (forward) columns else columns.descendingMap()
            for ((_, column) in groups) {
                checkCanceled()
                val scores = column.associateWith { id ->
                    val adjacent = neighbors[id].orEmpty().mapNotNull { edge ->
                        rows[if (forward) edge.from else edge.to]
                    }.sorted()
                    adjacent.getOrNull(adjacent.size / 2) ?: rows[id] ?: 0
                }
                val ordered = column.sortedBy { scores[it] }
                val pinned = ordered.indexOfFirst { it in spine }
                val middle = if (pinned >= 0) pinned else (ordered.size - 1) / 2
                ordered.forEachIndexed { i, id -> rows[id] = i - middle }
            }
        }
        val edges = component.flatMap { graph.outgoing[it].orEmpty() }
        val lanes = longEdgeLanes(edges, rank)
        val sizes = component.associateWith { graph.measure(it) }
        val vertical = hashMapOf<NodeId, Box>()
        var y = top + (lanes.values.maxOrNull()?.plus(1) ?: 0) * LANE_STEP
        for ((_, row) in component.groupBy { rows.getValue(it) }.toSortedMap()) {
            val anchor = y + row.maxOf { sizes.getValue(it).above }
            for (id in row) {
                val size = sizes.getValue(id)
                vertical[id] = Box(0, anchor - size.above, size.width, size.above + size.below, anchor)
            }
            y = anchor + row.maxOf { sizes.getValue(it).below } + 42
        }
        val routing = EdgeRouter(edges, vertical, top, lanes, rank)
        var left = MARGIN
        for ((column, ids) in columns) {
            checkCanceled()
            for (id in ids) boxes[id] = vertical.getValue(id).copy(x = left)
            left += sizes.getValue(ids.first()).width + routing.gap(column)
        }
        routes.addAll(routing.routes(boxes))
        top = y + 38
    }
    return GraphLayout(
        boxes, routes, (boxes.values.maxOfOrNull { it.right } ?: 0) + MARGIN,
        (boxes.values.maxOfOrNull { it.bottom } ?: 0) + MARGIN,
    )
}

private fun FrameGraph.spine(component: List<NodeId>, ranks: Map<NodeId, Int>): Set<NodeId> {
    val terminal = component.filterIsInstance<NodeId.Version>()
        .filter { it.generation > 0 && outgoing[it].isNullOrEmpty() }
        .maxWithOrNull(compareBy({ (nodes[it] as FrameNode.Resource).description?.kind == "Texture" },
            { it.event }, { ranks[it] }))
    var current: NodeId = terminal ?: component.maxBy { ranks.getValue(it) }
    val path = hashSetOf<NodeId>()
    while (path.add(current)) {
        val edge = incoming[current].orEmpty().maxWithOrNull(
            compareBy({ ranks.getValue(it.from) }, { it.confidence ?: Confidence.UNKNOWN }),
        ) ?: break
        current = edge.from
    }
    return path
}
