package slanglsp.editor.rendergraph

import java.awt.BasicStroke
import java.awt.geom.PathIterator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.Point
import slanglsp.gpu.graph.Route
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

internal class ConnectorTest {
    private val edge = FrameEdge(
        NodeId.Operation(1), NodeId.Version("image", 1, Region(), 1), ResourceAccess("image"),
    )

    @Test
    fun openChevronSitsInGapAndPointsAlongRoute() {
        val straight = Connector(Route(edge, listOf(Point(0, 0), Point(80, 0))))
        val upward = Connector(Route(edge, listOf(Point(0, 100), Point(40, 100), Point(40, 0), Point(80, 0))))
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
