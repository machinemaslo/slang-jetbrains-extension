package slanglsp.editor.rendergraph

import java.awt.geom.Path2D
import java.awt.geom.Point2D
import kotlin.math.atan2
import slanglsp.gpu.graph.Route

private const val HALF_GAP = 9.0

private data class Sample(val point: Point2D.Double, val distance: Double)

/** Split the rounded route once, in graph coordinates, keeping the full curve for hit testing. */
internal class Connector(route: Route) {
    val edge = route.edge
    val hitPath = route.curve()
    val bounds = hitPath.bounds
    val line = Path2D.Double()
    val chevron = Path2D.Double()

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
        val before = middle - HALF_GAP
        val after = middle + HALF_GAP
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
                chevron.transform(transform)
            }
            if (distance < after && after <= end) {
                val cut = at(after)
                line.moveTo(cut.x, cut.y)
            }
            if (end < before || end > after) line.lineTo(b.x, b.y)
        }
    }
}
