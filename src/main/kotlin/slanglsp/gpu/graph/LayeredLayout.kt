package slanglsp.gpu.graph

import slanglsp.gpu.model.Confidence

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
    val preserved: List<Route> = emptyList(),
)

private const val MARGIN = 32
internal const val PORT_STEP = 28

private data class CardSize(val width: Int, val above: Int, val below: Int)

/** Reserve the same field positions before and after a buffer sample arrives. */
internal const val FIELD_STEP = 22
internal fun FrameNode.Resource.fieldCenter(index: Int) = (if (push != null) 66 else 108) + index * FIELD_STEP

private fun FrameGraph.measure(id: NodeId, compact: Boolean): CardSize {
    val node = nodes.getValue(id)
    val fan = maxOf(incoming[id].orEmpty().size, outgoing[id].orEmpty().size)
    val ports = 14 + fan * (PORT_STEP / 4)
    if (compact) {
        // Summary cards have no individual rows. Only the visible edges need vertical space.
        val data = (node as? FrameNode.Resource)?.description
        if (data != null && data.width > 0 && data.kind != "Buffer") {
            val preview = (200L * data.height / data.width).coerceIn(88, 176).toInt()
            val half = maxOf(ports, 30 + preview / 2)
            return CardSize(224, half, half)
        }
        val width = if (node is FrameNode.Pass && !node.transfer) 240 else 200
        val half = maxOf(ports, 46)
        return CardSize(width, half, half)
    }
    if (node is FrameNode.Resource) {
        val data = node.description
        val (width, height) = when {
            node.push != null -> 268 to node.fieldCenter(node.push.fields.size.coerceIn(1, 3) - 1) + 40
            data?.kind == "Buffer" -> 268 to node.fieldCenter(2) + 40
            data != null && data.width > 0 -> {
                val preview = (244L * data.height / data.width).coerceIn(104, 192).toInt()
                272 to (CARD_HEADER + 40 + preview)
            }
            else -> 208 to 86
        }
        val history = if (node.id in previous || node.id in next) 24 else 0
        val half = maxOf((height + history) / 2, ports)
        return CardSize(width, half, half)
    }
    val pass = node as FrameNode.Pass
    fun ordinary(edges: List<FrameEdge>?) = edges.orEmpty().count { pass.group(it) == null }
    val reads = ordinary(incoming[id])
    val writes = ordinary(outgoing[id])
    val count = if (pass.stageRows > 0) reads + writes else maxOf(reads, writes)
    val width = when {
        pass.stageRows > 0 -> 384
        pass.transfer -> 304
        pass.groups.isNotEmpty() -> 332
        count > 1 -> 288
        incoming[id].isNullOrEmpty() || outgoing[id].isNullOrEmpty() -> 222
        else -> 254
    }
    val header = pass.groups.values.lastOrNull()?.bottom ?: passHeaderHeight(pass)
    if (count == 0) return CardSize(width, header / 2, header / 2 + 8)
    return CardSize(width, header + 22, 18 + PORT_STEP * (count - 1))
}

internal fun passHeaderHeight(pass: FrameNode.Pass): Int =
    if (pass.transfer && pass.stageRows == 0 && pass.event.command.isNotBlank()) CARD_HEADER + 72
    else if (pass.stageRows == 0 && pass.groups.isEmpty() && !pass.transfer) CARD_HEADER
    else pass.headerHeight

/** FrameGraphBuilder emits topological order: external inputs, operation, written versions. */
internal fun layout(graph: FrameGraph, checkCanceled: () -> Unit = {}, compact: Boolean = false): GraphLayout {
    if (graph.preserved.isNotEmpty()) {
        val linked = FrameGraph(graph.digest, graph.nodes, graph.edges + graph.preserved)
        val result = layout(linked, checkCanceled, compact)
        val history = graph.preserved.toHashSet()
        val (retained, flow) = result.routes.partition { it.edge in history }
        return result.copy(routes = flow, preserved = retained)
    }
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
        val sizes = component.associateWith { graph.measure(it, compact) }
        val vertical = hashMapOf<NodeId, Box>()
        val start = top + (lanes.values.maxOrNull()?.plus(1) ?: 0) * LANE_STEP
        var y = start
        for ((_, row) in component.groupBy { rows.getValue(it) }.toSortedMap()) {
            val anchor = y + row.maxOf { sizes.getValue(it).above }
            for (id in row) {
                val size = sizes.getValue(id)
                vertical[id] = Box(0, anchor - size.above, size.width, size.above + size.below, anchor)
            }
            y = anchor + row.maxOf { sizes.getValue(it).below } + if (compact) 28 else 42
        }
        for (column in columns.values) {
            graph.placeBindings(column, vertical, start, compact)
        }
        val routing = EdgeRouter(edges, vertical, top, lanes, rank, graph, compact)
        val gutters = hashMapOf<Int, Int>()
        var left = MARGIN
        for ((column, ids) in columns) {
            checkCanceled()
            val width = ids.maxOf { sizes.getValue(it).width }
            for (id in ids) boxes[id] = vertical.getValue(id).copy(x = left)
            gutters[column] = left + width
            left += width + routing.gap(column)
        }
        routes.addAll(routing.routes(boxes, gutters))
        top = vertical.values.maxOf { it.bottom } + 72
    }
    return GraphLayout(
        boxes, routes, (boxes.values.maxOfOrNull { it.right } ?: 0) + MARGIN,
        (boxes.values.maxOfOrNull { it.bottom } ?: 0) + MARGIN,
    )
}

/** Fit single-use parameters beside their pass instead of spacing them by the tallest image in each row. */
private fun FrameGraph.placeBindings(column: List<NodeId>, boxes: MutableMap<NodeId, Box>, start: Int, compact: Boolean) {
    // A sole buffer output can line up with the writer's declaration without moving adjacent images.
    val ordered = column.sortedBy { boxes.getValue(it).y }
    for ((i, id) in ordered.withIndex()) {
        val resource = nodes[id] as? FrameNode.Resource ?: continue
        if (resource.description?.kind != "Buffer" || resource.external) continue
        val writer = incoming[id]?.singleOrNull() ?: continue
        val pass = nodes[writer.from] as? FrameNode.Pass ?: continue
        if (pass.stageRows == 0 || pass.groups.isNotEmpty() || outgoing[pass.id]?.size != 1) continue
        val target = boxes.getValue(pass.id).portY + if (compact) 0 else incoming[pass.id].orEmpty().size * PORT_STEP
        val box = boxes.getValue(id)
        val top = target - box.height / 2
        val low = ordered.getOrNull(i - 1)?.let { boxes.getValue(it).bottom + 30 } ?: start
        val high = ordered.getOrNull(i + 1)?.let { boxes.getValue(it).y - 30 - box.height } ?: Int.MAX_VALUE
        if (top in low..high) boxes[id] = box.copy(y = top, portY = target)
    }

    val groups = column.filterIsInstance<NodeId.Version>().mapNotNull { id ->
        val resource = nodes[id] as? FrameNode.Resource ?: return@mapNotNull null
        if (id.generation != 0 || resource.push == null && resource.description?.kind != "Buffer") return@mapNotNull null
        val edge = outgoing[id]?.singleOrNull() ?: return@mapNotNull null
        val pass = nodes[edge.to] as? FrameNode.Pass ?: return@mapNotNull null
        if (pass.group(edge) != null) return@mapNotNull null
        pass.id to id
    }.groupBy({ it.first }, { it.second })
    if (groups.isEmpty()) return

    val gap = 24
    val movable = groups.values.flatten().toHashSet()
    val occupied = column.filterNot { it in movable }.map { boxes.getValue(it) }.sortedBy { it.y }
    var low = start
    var index = 0
    for ((pass, ids) in groups.entries.sortedBy { boxes.getValue(it.key).portY }) {
        val first = boxes.getValue(pass).portY - if (compact) (ids.size - 1) * PORT_STEP / 2 else 0
        val height = ids.sumOf { boxes.getValue(it).height + gap } - gap
        val ideal = first + (ids.size - 1) * PORT_STEP / 2 - height / 2 +
            (boxes.getValue(ids.last()).height - boxes.getValue(ids.first()).height) / 2
        while (index < occupied.size) {
            val fixed = occupied[index]
            val last = fixed.y - gap - height
            if (last >= low && (ideal <= last || ideal - last <= fixed.bottom + gap - ideal)) break
            low = fixed.bottom + gap
            index++
        }
        val high = occupied.getOrNull(index)?.let { it.y - gap - height } ?: Int.MAX_VALUE
        var y = ideal.coerceIn(low, high)
        for ((i, id) in ids.withIndex()) {
            val box = boxes.getValue(id)
            val socket = (first + i * PORT_STEP).coerceIn(y + 10, y + box.height - 10)
            boxes[id] = box.copy(y = y, portY = socket)
            y += box.height + gap
        }
        low = y
    }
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
