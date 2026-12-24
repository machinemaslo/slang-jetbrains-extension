package slanglsp.editor.rendergraph

import java.awt.Rectangle
import java.awt.geom.Rectangle2D
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("gpu")
@Tag("platform")
internal class SpatialIndexTest {
    @Test
    fun clippingKeepsStraightPathsAtTheBoundaryAndPreservesDrawingOrder() {
        val paths = List(257) { Rectangle(it * 10, 40, 10, 0) }
        val index = SpatialIndex(paths) { it }
        val point = Rectangle2D.Double(1280.0, 40.0, 0.0, 0.0)
        val candidates = buildList { index.candidates(point) { add(it) } }
        assertTrue(candidates.size < paths.size)
        assertEquals(paths.slice(127..128), candidates.filter { it.minX <= point.x && it.maxX >= point.x })

        val full = Rectangle(0, 0, 3000, 100)
        assertEquals(paths, buildList { index.candidates(full) { add(it) } })
        val outside = Rectangle(0, 41, 3000, 100)
        index.candidates(outside) { error("Expected the whole subtree to be skipped") }
    }
}
