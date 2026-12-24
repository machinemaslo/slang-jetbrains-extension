package slanglsp.editor.rendergraph

import java.awt.Rectangle
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import kotlin.math.atan2
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.Point
import slanglsp.gpu.graph.Route

private const val HALF_GAP = 9.0

private data class Sample(val point: Point2D.Double, val distance: Double)

/** Split only the reserved first stub. The individual branches retain their own routes and hit targets. */
internal class Trunk(val source: NodeId.Version, routes: List<Route>) {
    val links = routes.map { it.edge }
    val confidence = links.first().confidence
    private val ports = routes.map { it.points.first() }
    val top = ports.minOf { it.y }
    val bottom = ports.maxOf { it.y }
    val socket = Point(ports.first().x, (top + bottom) / 2)
    val x = socket.x + 12
    val path = Path2D.Double().apply {
        moveTo(socket.x.toDouble(), socket.y.toDouble())
        lineTo(x.toDouble(), socket.y.toDouble())
        moveTo(x.toDouble(), top.toDouble())
        lineTo(x.toDouble(), bottom.toDouble())
    }
}

internal fun trunks(routes: List<Route>) = routes.filter { it.edge.from is NodeId.Version }
    .groupBy { it.edge.from as NodeId.Version }
    .filterValues { group -> group.size >= 3 && group.all { it.edge.confidence == group.first().edge.confidence } }
    .mapValues { (id, group) -> Trunk(id, group) }

/** Split the rounded route once, in graph coordinates, keeping the full curve for hit testing. */
internal class Connector(route: Route, val trunk: Trunk? = null, markerScale: Double = 1.0) {
    val edge = route.edge
    val output = trunk?.socket ?: route.points.first()
    val input = route.points.last()
    val hitPath = if (trunk == null) route.curve() else {
        val branch = route.points.first().copy(x = trunk.x)
        route.copy(points = listOf(branch) + route.points.drop(1)).curve()
    }
    val bounds: Rectangle = hitPath.bounds
    val line = Path2D.Double()
    val chevron = Path2D.Double()

    /** Several branches can fit inside one pointer tolerance at overview zoom. */
    fun distanceSquared(x: Double, y: Double): Double {
        val iterator = hitPath.getPathIterator(null, 0.25)
        val position = DoubleArray(2)
        iterator.currentSegment(position)
        iterator.next()
        var best = Double.POSITIVE_INFINITY
        while (!iterator.isDone) {
            val startX = position[0]
            val startY = position[1]
            iterator.currentSegment(position)
            best = minOf(best, Line2D.ptSegDistSq(startX, startY, position[0], position[1], x, y))
            iterator.next()
        }
        return best
    }

    init {
        val points = mutableListOf<Sample>()
        val coordinates = DoubleArray(2)
        val iterator = hitPath.getPathIterator(null, 0.1)
        while (!iterator.isDone) {
            iterator.currentSegment(coordinates)
            val point = Point2D.Double(coordinates[0], coordinates[1])
            val previous = points.lastOrNull()
            if (point != previous?.point) {
                val distance = if (previous == null) 0.0 else previous.distance + previous.point.distance(point)
                points.add(Sample(point, distance))
            }
            iterator.next()
        }

        val middle = points.last().distance / 2
        val factor = minOf(markerScale, middle / (HALF_GAP * 1.6))
        val before = middle - HALF_GAP * factor
        val after = middle + HALF_GAP * factor
        val first = points.first().point
        line.moveTo(first.x, first.y)
        for (i in 1 until points.size) {
            val (a, distance) = points[i - 1]
            val (b, end) = points[i]
            fun at(position: Double): Point2D.Double {
                val ratio = (position - distance) / (end - distance)
                return Point2D.Double(a.x + (b.x - a.x) * ratio, a.y + (b.y - a.y) * ratio)
            }
            if (distance < before && before <= end) {
                val cut = at(before)
                line.lineTo(cut.x, cut.y)
            }
            if (distance < middle && middle <= end) {
                val center = at(middle)
                chevron.moveTo(-3.5, -5.0)
                chevron.lineTo(3.5, 0.0)
                chevron.lineTo(-3.5, 5.0)
                val transform = java.awt.geom.AffineTransform.getTranslateInstance(center.x, center.y)
                transform.rotate(atan2(b.y - a.y, b.x - a.x))
                transform.scale(factor, factor)
                chevron.transform(transform)
            }
            if (distance < after && after <= end) {
                val cut = at(after)
                line.moveTo(cut.x, cut.y)
            }
            if (end !in before..after) line.lineTo(b.x, b.y)
        }
    }
}
