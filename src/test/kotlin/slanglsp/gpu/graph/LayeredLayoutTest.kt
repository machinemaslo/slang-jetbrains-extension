package slanglsp.gpu.graph

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.DescriptorSlot
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

@Tag("gpu")
@Tag("platform")
internal class LayeredLayoutTest {
    @Test
    fun summaryShrinksTheLayoutAndKeepsConnectionsOnCardEdges() {
        val shader = PassShader("fill", "Compute", "main", "fill.comp.slang")
        val pass = FrameNode.Pass(FrameEvent(5), OperationKind.COMPUTE, listOf(shader))
        val inputs = (0..8).map { FrameNode.Resource(NodeId.Version("tex$it", 0, Region(), 5), null) }
        val output = FrameNode.Resource(NodeId.Version("tiles", 1, Region(), 5), GpuResource("tiles", "Buffer"))
        val edges = inputs.map { FrameEdge(it.id, pass.id, ResourceAccess(it.id.resource)) } +
            FrameEdge(pass.id, output.id, ResourceAccess("tiles", AccessMode.WRITE))
        val graph = FrameGraph("summary", (inputs + listOf(pass, output)).associateBy { it.id }, edges)
        val detailed = layout(graph)
        val compact = layout(graph, compact = true)
        assertTrue(compact.width < detailed.width && compact.height < detailed.height)
        assertEquals(edges.toSet(), compact.routes.map { it.edge }.toSet())
        val small = compact.boxes.getValue(pass.id)
        val large = detailed.boxes.getValue(pass.id)
        assertTrue(small.width < large.width && small.height < large.height)
        for ((edge, points) in compact.routes) {
            val from = compact.boxes.getValue(edge.from)
            val to = compact.boxes.getValue(edge.to)
            assertEquals(from.right, points.first().x)
            assertEquals(to.x, points.last().x)
            assertTrue(points.first().y in from.y..from.bottom)
            assertTrue(points.last().y in to.y..to.bottom)
        }
    }

    @Test
    fun compactCardsShareAGutterWithoutStretchingOrRoutingThroughNeighbors() {
        val producer = FrameNode.Pass(FrameEvent(1), OperationKind.COMPUTE, emptyList())
        val consumer = FrameNode.Pass(FrameEvent(2), OperationKind.DRAW, emptyList())
        val image = FrameNode.Resource(NodeId.Version("image", 1, Region(), 1),
            GpuResource("image", "Texture", width = 256, height = 256))
        val buffer = FrameNode.Resource(NodeId.Version("buffer", 1, Region(), 1),
            GpuResource("buffer", "Buffer", size = 480))
        val nodes = listOf(producer, image, buffer, consumer).associateBy { it.id }
        val edges = listOf(image, buffer).flatMap {
            listOf(
                FrameEdge(producer.id, it.id, ResourceAccess(it.id.resource, AccessMode.WRITE)),
                FrameEdge(it.id, consumer.id, ResourceAccess(it.id.resource, AccessMode.READ)),
            )
        }
        val scene = layout(FrameGraph("mixed", nodes, edges))
        val large = scene.boxes.getValue(image.id)
        val small = scene.boxes.getValue(buffer.id)
        assertEquals(large.x, small.x)
        assertTrue(small.width < large.width && small.height < large.height)
        val route = scene.routes.single { it.edge.from == buffer.id }
        assertEquals(small.right, route.points.first().x)
        assertTrue(route.points.drop(1).all { it.x > large.right })
    }

    @Test
    fun rootTablePreservesOverlappingRegisterClassesAndNativeAddresses() {
        val slots = listOf(
            DescriptorSlot(4, 0, 1, "SRV", "accessed", "table", "t0, space2"),
            DescriptorSlot(4, 1, 1, "UAV", "accessed", "table", "u0, space2"),
        )
        val pass = FrameNode.Pass(FrameEvent(5, descriptors = slots), OperationKind.COMPUTE, emptyList())
        val input = FrameNode.Resource(NodeId.Version("input", 0, Region(), 5), null)
        val output = FrameNode.Resource(NodeId.Version("output", 1, Region(), 5), null)
        val read = ResourceAccess("input", AccessMode.READ, slot = 0, space = 2,
            groupIndex = 4, portIndex = 0, address = "t0, space2")
        val write = read.copy(resource = "output", mode = AccessMode.WRITE, portIndex = 1, address = "u0, space2")
        val edges = listOf(FrameEdge(input.id, pass.id, read), FrameEdge(pass.id, output.id, write))
        val graph = FrameGraph("dx", listOf(input, pass, output).associateBy { it.id }, edges)
        val visual = graph.project(GraphView(expanded = setOf(DescriptorKey(pass.id, 4))))
        val table = (visual.nodes.getValue(pass.id) as FrameNode.Pass).groups.getValue(4)
        val scene = layout(visual)
        val box = scene.boxes.getValue(pass.id)
        for ((edge, points) in scene.routes) {
            val point = if (edge.to == pass.id) points.last() else points.first()
            val slot = checkNotNull(table.slotAt((point.y - box.y).toDouble()))
            assertEquals(edge.access.address, slots[slot].address)
        }
        assertEquals(edges.toSet(), visual.trace(pass.id))
    }

    @Test
    fun bindlessProjectionKeepsObservedElementsAndDoesNotInventDependencies() {
        val slots = listOf(
            DescriptorSlot(0, 7, 4096, "SAMPLED_IMAGE", "accessed"),
            DescriptorSlot(1, 0, 1, "SAMPLER", "declared"),
        )
        val pass = FrameNode.Pass(FrameEvent(5, descriptors = slots), OperationKind.DRAW, emptyList())
        val inputs = (0 until 130).map { FrameNode.Resource(NodeId.Version("tex$it", 0, Region(), 5), null) }
        val edges = inputs.mapIndexed { i, input ->
            FrameEdge(input.id, pass.id, ResourceAccess(input.id.resource, AccessMode.READ,
                space = 0, slot = 7, element = i.toLong()))
        }
        val graph = FrameGraph("bindless", (inputs + pass).associateBy { it.id }, edges)
        val compact = graph.project(GraphView())
        assertEquals(1, compact.nodes.size)
        assertTrue(layout(compact).routes.isEmpty())
        val group = (compact.nodes.getValue(pass.id) as FrameNode.Pass).groups.values.single()
        assertEquals(edges, group.bySlot.getValue(7))
        assertEquals(4096, group.slots.single().count)
        val full = graph.project(GraphView(GraphMode.FULL, setOf(group.id)))
        assertEquals(1, full.nodes.size)
        assertEquals(2, (full.nodes.getValue(pass.id) as FrameNode.Pass).groups.size)
        assertTrue(full.trace(pass.id).isEmpty())
        assertEquals(edges, graph.project(GraphView(GraphMode.FLOW)).edges)
        assertEquals(edges.toSet(), graph.trace(pass.id))
    }

    @Test
    fun descriptorRowsRouteReadsAndWritesDirectlyToTheSameBinding() {
        val slots = listOf(DescriptorSlot(2, 1, 1, "IMAGE"), DescriptorSlot(2, 2, 1, "STORAGE_BUFFER"))
        val pass = FrameNode.Pass(FrameEvent(5, descriptors = slots), OperationKind.COMPUTE, emptyList())
        fun resource(name: String, generation: Int) = FrameNode.Resource(NodeId.Version(name, generation, Region(), 5), null)
        val image = resource("image", 0)
        val before = resource("buffer", 0)
        val after = resource("buffer", 1)
        val modify = ResourceAccess("buffer", AccessMode.MODIFY, space = 2, slot = 2)
        val edges = listOf(
            FrameEdge(image.id, pass.id, ResourceAccess("image", AccessMode.READ, space = 2, slot = 1)),
            FrameEdge(before.id, pass.id, modify),
            FrameEdge(pass.id, after.id, modify),
        )
        val graph = FrameGraph("ports", listOf(image, before, pass, after).associateBy { it.id }, edges)
        val compact = layout(graph.project(GraphView()))
        val compactReads = compact.routes.filter { it.edge.to == pass.id }.map { it.points.last().y }
        assertTrue(kotlin.math.abs(compactReads.first() - compactReads.last()) <= 24)
        val expanded = graph.project(GraphView(expanded = setOf(DescriptorKey(pass.id, 2))))
        val scene = layout(expanded)
        assertEquals(graph.nodes.keys, scene.boxes.keys)
        assertEquals(edges.toSet(), scene.routes.map { it.edge }.toSet())
        val group = (expanded.nodes.getValue(pass.id) as FrameNode.Pass).groups.getValue(2)
        val box = scene.boxes.getValue(pass.id)
        for ((edge, points) in scene.routes) {
            val port = if (edge.to == pass.id) points.last() else points.first()
            assertEquals(edge.access.slot.toInt(), group.slotAt((port.y - box.y).toDouble()))
        }
    }

    @Test
    fun denseFanOutAndBypassesNeverShareLineSegments() {
        val source = FrameNode.Resource(NodeId.Version("image", 0, Region(), 0), null)
        val passes = (1L..18L).map { FrameNode.Pass(FrameEvent(it), OperationKind.DRAW, emptyList()) }
        val bridge = FrameNode.Resource(NodeId.Version("bridge", 1, Region(), 1), null)
        val nodes = (listOf(source, passes.first(), bridge) + passes.drop(1)).associateBy { it.id }
        val edges = buildList {
            passes.mapTo(this) { FrameEdge(source.id, it.id, ResourceAccess("image")) }
            add(FrameEdge(passes.first().id, bridge.id, ResourceAccess("bridge")))
            passes.drop(9).mapTo(this) { FrameEdge(bridge.id, it.id, ResourceAccess("bridge")) }
        }
        val graph = FrameGraph("dense", nodes, edges)
        for (compact in listOf(false, true)) {
            val routes = layout(graph, compact = compact).routes
            assertEquals(edges.size, routes.size)
            assertSeparateSegments(routes)
        }
    }

    private fun assertSeparateSegments(routes: List<Route>) {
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
        val nodes = (chain + listOf(independent, branch)).associateBy { it.id }
        val edges = (chain.zipWithNext() + listOf(chain[1] to chain[4], chain[1] to branch)).map { (a, b) ->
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
