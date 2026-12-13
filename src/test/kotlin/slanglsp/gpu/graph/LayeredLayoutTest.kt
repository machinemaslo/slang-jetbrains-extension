package slanglsp.gpu.graph

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

internal class LayeredLayoutTest {
    @Test
    fun denseFanOutAndBypassesNeverShareLineSegments() {
        val source = FrameNode.Resource(NodeId.Version("image", 0, Region(), 0), null)
        val passes = (1L..18L).map { FrameNode.Pass(FrameEvent(it), OperationKind.DRAW, emptyList()) }
        val bridge = FrameNode.Resource(NodeId.Version("bridge", 1, Region(), 1), null)
        val nodes = (listOf(source, passes.first(), bridge) + passes.drop(1)).associateBy { it.id }
        val edges = passes.map { FrameEdge(source.id, it.id, ResourceAccess("image")) } +
            FrameEdge(passes.first().id, bridge.id, ResourceAccess("bridge")) +
            passes.drop(9).map { FrameEdge(bridge.id, it.id, ResourceAccess("bridge")) }
        val routes = layout(FrameGraph("dense", nodes, edges)).routes
        assertEquals(edges.size, routes.size)
        val segments = routes.flatMap { it.points.zipWithNext() }
        for ((i, segment) in segments.withIndex()) {
            val (a, b) = segment
            for ((c, d) in segments.drop(i + 1)) {
                if (a.x == b.x && a.x == c.x && a.x == d.x) {
                    assertTrue(maxOf(a.y, b.y) <= minOf(c.y, d.y) || maxOf(c.y, d.y) <= minOf(a.y, b.y))
                }
                if (a.y == b.y && a.y == c.y && a.y == d.y) {
                    assertTrue(b.x <= c.x || d.x <= a.x)
                }
            }
        }
    }

    @Test
    fun routesFanOutPastIntermediateNodesAndSeparatesUnrelatedWork() {
        fun pass(event: Long) = FrameNode.Pass(FrameEvent(event), OperationKind.DRAW, emptyList())
        fun output(event: Long) = FrameNode.Resource(NodeId.Version("image", event.toInt(), Region(), event), null)
        val chain = listOf(pass(1), output(1), pass(2), output(2), pass(3), output(3))
        val independent = pass(4)
        val branch = pass(5)
        val nodes = (chain + independent + branch).associateBy { it.id }
        val edges = (chain.zipWithNext() + (chain[1] to chain[4]) + (chain[1] to branch)).map { (a, b) ->
            FrameEdge(a.id, b.id, ResourceAccess("image"))
        }
        val graph = FrameGraph("test", nodes, edges)
        val branchPath = graph.trace(branch.id)
        assertEquals(setOf(edges.first(), edges.last()), branchPath)
        assertEquals(branchPath, graph.trace(chain[1].id, edges.last()))
        assertEquals(edges.toSet(), graph.trace(chain[1].id))
        assertTrue(graph.trace(independent.id).isEmpty())
        val scene = layout(graph)
        assertEquals(scene, layout(graph))
        assertEquals(edges.size, scene.routes.size)
        val boxes = scene.boxes
        assertTrue(chain.all { boxes.getValue(it.id).bottom < boxes.getValue(independent.id).y })
        for ((key, a) in boxes) {
            for ((other, b) in boxes) {
                if (key == other) continue
                assertTrue(a.right <= b.x || b.right <= a.x || a.bottom <= b.y || b.bottom <= a.y)
            }
        }
        for ((edge, points) in scene.routes) {
            assertEquals(boxes.getValue(edge.from).right, points.first().x)
            assertEquals(boxes.getValue(edge.to).x, points.last().x)
            for ((a, b) in points.zipWithNext()) {
                assertTrue(a.x == b.x || a.y == b.y && a.x < b.x)
                for (box in boxes.values) {
                    assertTrue(b.x <= box.x || a.x >= box.right ||
                        maxOf(a.y, b.y) <= box.y || minOf(a.y, b.y) >= box.bottom)
                }
            }
        }
    }
}
