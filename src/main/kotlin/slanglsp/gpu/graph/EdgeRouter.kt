package slanglsp.gpu.graph

import java.util.PriorityQueue

internal data class Point(val x: Int, val y: Int)
internal data class Route(val edge: FrameEdge, val points: List<Point>)

internal const val LANE_STEP = 18
private const val MIN_GAP = 78

/** Interval partitioning: tracks can be reused only after the previous run has ended. */
private class Tracks {
    private val active = PriorityQueue(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))
    private val free = PriorityQueue<Int>()
    var count = 0
        private set

    fun reserve(start: Int, end: Int): Int {
        while (active.isNotEmpty() && active.peek().first <= start) free.add(active.remove().second)
        val track = free.poll() ?: count++
        active.add(end to track)
        return track
    }
}

/** Long connections run above intervening columns. Index by occurrence, including parallel accesses. */
internal fun longEdgeLanes(edges: List<FrameEdge>, rank: Map<NodeId, Int>): Map<Int, Int> {
    val tracks = Tracks()
    val result = hashMapOf<Int, Int>()
    for (i in edges.indices.sortedBy { rank.getValue(edges[it].from) }) {
        val start = rank.getValue(edges[i].from)
        val end = rank.getValue(edges[i].to)
        if (end > start + 1) result[i] = tracks.reserve(start, end)
    }
    return result
}

private class Run(val start: Int, val end: Int) {
    val low = minOf(start, end)
    val high = maxOf(start, end)
    var track = 0
}

/** Plan both ends of bypasses together with local bends before setting the column widths. */
internal class EdgeRouter(
    private val edges: List<FrameEdge>,
    vertical: Map<NodeId, Box>,
    top: Int,
    lanes: Map<Int, Int>,
    private val rank: Map<NodeId, Int>,
) {
    private val starts = IntArray(edges.size)
    private val ends = IntArray(edges.size)
    private val exits = arrayOfNulls<Run>(edges.size)
    private val entries = arrayOfNulls<Run>(edges.size)
    private val widths = hashMapOf<Int, Int>()

    init {
        val gutters = hashMapOf<Int, MutableList<Run>>()
        fun run(column: Int, start: Int, end: Int): Run {
            val bend = Run(start, end)
            gutters.getOrPut(column) { mutableListOf() }.add(bend)
            return bend
        }

        // A left and right stub at the same height must belong to the same connection.
        // Place operation ports first, then stagger conflicting resource ports by a quarter row.
        val occupied = hashMapOf<Pair<Int, Int>, Int>()
        for (operation in listOf(true, false)) {
            for (out in listOf(true, false)) {
                val groups = edges.indices.groupBy { if (out) edges[it].from else edges[it].to }
                for ((id, group) in groups) {
                    if ((id is NodeId.Operation) != operation) continue
                    val column = rank.getValue(id) - if (out) 0 else 1
                    val anchor = vertical.getValue(id).portY
                    val sorted = group.sortedBy {
                        vertical.getValue(if (out) edges[it].to else edges[it].from).portY
                    }
                    for ((j, index) in sorted.withIndex()) {
                        val y = if (operation) {
                            val port = anchor + j * PORT_STEP
                            occupied[column to port] = index
                            port
                        } else {
                            val port = anchor + (2 * j - sorted.lastIndex) * (PORT_STEP / 4)
                            val other = occupied[column to port]
                            if (other != null && other != index) port + PORT_STEP / 4 else port
                        }
                        if (out) starts[index] = y else ends[index] = y
                    }
                }
            }
        }
        for ((i, edge) in edges.withIndex()) {
            val column = rank.getValue(edge.from)
            val lane = lanes[i]
            if (lane != null) {
                val y = top + lane * LANE_STEP
                exits[i] = run(column, starts[i], y)
                entries[i] = run(rank.getValue(edge.to) - 1, y, ends[i])
            } else if (starts[i] != ends[i]) {
                exits[i] = run(column, starts[i], ends[i])
            }
        }
        for ((column, runs) in gutters) {
            val tracks = Tracks()
            for (bend in runs.sortedWith(compareBy({ it.low }, { it.high }))) {
                bend.track = tracks.reserve(bend.low, bend.high + LANE_STEP)
            }
            // Grow in pairs, keeping the middle clear for straight-through chevrons.
            widths[column] = MIN_GAP + (tracks.count - 1) / 2 * 2 * LANE_STEP
        }
    }

    fun gap(column: Int) = widths[column] ?: MIN_GAP

    fun routes(boxes: Map<NodeId, Box>): List<Route> = edges.mapIndexed { i, edge ->
        val start = Point(boxes.getValue(edge.from).right, starts[i])
        val end = Point(boxes.getValue(edge.to).x, ends[i])
        val points = buildList {
            fun bend(run: Run, left: Int, width: Int) {
                val inset = LANE_STEP * (1 + run.track / 2)
                val x = if (run.track % 2 == 0) left + inset else left + width - inset
                add(Point(x, run.start))
                add(Point(x, run.end))
            }
            add(start)
            exits[i]?.let { bend(it, start.x, gap(rank.getValue(edge.from))) }
            entries[i]?.let {
                val width = gap(rank.getValue(edge.to) - 1)
                bend(it, end.x - width, width)
            }
            add(end)
        }
        Route(edge, points)
    }
}
