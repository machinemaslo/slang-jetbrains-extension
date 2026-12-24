package slanglsp.editor.rendergraph

import java.awt.BasicStroke
import java.awt.geom.PathIterator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.Point
import slanglsp.gpu.graph.Route
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

@Tag("gpu")
@Tag("platform")
internal class ConnectorTest {
    private val edge = FrameEdge(
        NodeId.Operation(1), NodeId.Version("image", 1, Region(), 1), ResourceAccess("image"),
    )

    @Test
    fun sharedStemKeepsBranchDirectionsAndConfidenceDistinct() {
        val routes = (1..3).map {
            Route(FrameEdge(edge.to, NodeId.Operation(it.toLong()), edge.access, Confidence.PROBABLE),
                listOf(Point(0, it * 14), Point(78, it * 14)))
        }
        val trunk = trunks(routes).values.single()
        assertEquals(Point(0, 28), trunk.socket)
        for (route in routes) {
            val branch = Connector(route, trunk, 2.2)
            assertEquals(trunk.x, branch.bounds.x)
            assertEquals(route.points.last(), branch.input)
            assertTrue(branch.chevron.bounds2D.height * 0.25 >= 5)
            assertEquals(0.0, branch.distanceSquared(55.0, branch.input.y.toDouble()))
            assertEquals(196.0, branch.distanceSquared(55.0, branch.input.y + 14.0))
        }
        val other = routes.first().copy(edge = routes.first().edge.copy(confidence = Confidence.VERIFIED))
        assertTrue(trunks(routes.drop(1) + other).isEmpty())
        val strokes = GraphStrokes(0.25).normal
        assertEquals(null, strokes.forLevel(Confidence.VERIFIED).dashArray)
        assertFalse(strokes.forLevel(Confidence.PROBABLE).dashArray.contentEquals(strokes.forLevel(null).dashArray))
    }

    @Test
    fun openChevronSitsInGapAndPointsAlongRoute() {
        val straight = Connector(Route(edge, listOf(Point(0, 0), Point(80, 0))))
        val upward = Connector(Route(edge, listOf(Point(0, 100), Point(40, 100), Point(40, 0), Point(80, 0))))
        assertEquals(9.0, upward.distanceSquared(37.0, 50.0))
        for (connector in listOf(straight, upward)) {
            val marker = connector.chevron.bounds2D
            assertEquals(40.0, marker.centerX, 0.01)
            assertEquals(if (connector === straight) 0.0 else 50.0, marker.centerY, 0.01)
            assertFalse(BasicStroke(5f).createStrokedShape(connector.line).intersects(marker))
            val path = connector.chevron.getPathIterator(null)
            val point = DoubleArray(2)
            for (step in 0..2) {
                assertEquals(if (step == 0) PathIterator.SEG_MOVETO else PathIterator.SEG_LINETO, path.currentSegment(point))
                if (step == 1) {
                    if (connector === straight) assertEquals(marker.maxX, point[0], 0.01)
                    else assertEquals(marker.minY, point[1], 0.01)
                }
                path.next()
            }
            assertTrue(path.isDone)
        }
    }
}
