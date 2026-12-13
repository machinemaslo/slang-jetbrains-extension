package slanglsp.gpu

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.frameGraph
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature

internal class ResourceVersionsTest {
    private val source = """[shader("compute")] void dispatch() {}"""
    private val pixel = """[shader("fragment")] float4 main() : SV_Target { return 1; }"""
    private val workspace = ShaderWorkspace(mapOf("compute.slang" to source, "pixel.slang" to pixel), "config")
    private val compute = ShaderModule(
        entry = "dispatch", stage = "Compute", sources = listOf(DebugSource("compute.slang", sourceDigest(source))),
        bindings = listOf(Binding("read", "input", 1, 2), Binding("storage", "output", 1, 3)),
    )
    private val fragment = ShaderModule(
        entry = "main", stage = "Pixel", sources = listOf(DebugSource("pixel.slang", sourceDigest(pixel))),
        outputs = listOf(Signature(slot = 0, system = "ColorOutput")),
    )
    private val region = Region(mips = 1, layers = 1)
    private val write = ResourceAccess("a", AccessMode.WRITE, "ColorTarget", region = region, shader = "p", slot = 0)
    private val read = ResourceAccess("a", AccessMode.READ, "CS_Resource", region = region, shader = "c", slot = 2, space = 1)
    private val modify = read.copy(mode = AccessMode.MODIFY, evidence = "CS_RWResource", slot = 3)

    private fun graph(
        vararg events: List<ResourceAccess>,
        resources: List<GpuResource> = listOf(GpuResource("a", "Texture"), GpuResource("b", "Texture")),
    ): ResourceVersions {
        val frame = FrameAnalysis(
            shaders = mapOf("p" to fragment, "c" to compute),
            resources = resources,
            events = events.mapIndexed { i, accesses -> FrameEvent(i + 1L, accesses = accesses) },
        )
        return ResourceVersions(
            CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
                null, null, 0, 0, emptySet(), false, frame,
            ), workspace, "config",
        )
    }

    @Test
    fun diagramSeparatesVersionsAndRetainsUnresolvedAccessesWhenFiltering() {
        val versions = graph(listOf(write), listOf(read), listOf(modify), listOf(read))
        val diagram = frameGraph(versions)
        val first = NodeId.Version("a", 1, region, 1)
        val second = NodeId.Version("a", 2, region, 3)
        assertEquals(null, diagram.incoming.getValue(first).single().confidence)
        assertEquals(listOf(Confidence.VERIFIED, Confidence.PROBABLE),
            diagram.outgoing.getValue(first).map { it.confidence })
        assertEquals(NodeId.Operation(3), diagram.incoming.getValue(second).single().from)
        assertEquals(NodeId.Operation(4), diagram.outgoing.getValue(second).single().to)
        val filtered = frameGraph(versions, probable = false)
        assertTrue(filtered.edges.none { it.confidence == Confidence.PROBABLE })
        assertEquals(NodeId.Version("a", 0, region, 3), filtered.incoming.getValue(NodeId.Operation(3)).single().from)
        assertEquals(first, filtered.incoming.getValue(NodeId.Operation(2)).single().from)
    }

    @Test
    fun multipleTargetsConsumersViewsAndComputeToGraphics() {
        val unused = write.copy(resource = "b", slot = 1)
        val result = graph(
            listOf(write.copy(view = "color"), unused),
            listOf(read.copy(view = "first")), listOf(read.copy(view = "second")),
            listOf(modify), listOf(read.copy(shader = "p", evidence = "PS_Resource")),
        )
        assertEquals(listOf("first", "second"), result.connections.take(2).map { it.consumer.access.view })
        assertEquals(AccessMode.MODIFY, result.connections[2].consumer.access.mode)
        assertTrue(result.connections.none { it.version.resource == "b" })
        assertEquals(4L, result.connections.last().version.writer?.event)
        assertEquals(Confidence.PROBABLE, result.connections.last().confidence)
        val permutation = compute.copy(options = listOf("-DSHADOWS=1"), binary = "changed")
        val missing = permutation.copy(sources = emptyList())
        assertEquals(Confidence.UNKNOWN, workspace.match("permutation", missing, "config").confidence)
        assertEquals(Confidence.VERIFIED, workspace.match("original", compute, "config").confidence)
    }

    @Test
    fun captureDiagnosticsRequirePositiveEvidence() {
        val shader = fragment.copy(outputs = listOf(fragment.outputs.single().copy(type = "UInt")))
        val image = GpuResource("a", "Texture")
        assertEquals(FindingKind.ATTACHMENT, mismatch(shader, write.copy(component = "UNorm"), image, null))
        assertEquals(null, mismatch(shader, write, image, null))
        val buffer = Binding(resourceKind = "Buffer", stride = 16)
        assertEquals(FindingKind.DESCRIPTOR, mismatch(compute, read, image, buffer))
        assertEquals(FindingKind.LAYOUT, mismatch(compute, read.copy(stride = 12), image.copy(kind = "Buffer"), buffer))
        assertEquals(FindingKind.UNBOUND, mismatch(compute, read.copy(evidence = "Unbound"), null, buffer))
        val pending = PendingOutputs()
        val site = Endpoint("file", Fact(Kind.OUTPUT, "color", 0))
        val findings = mutableListOf<Pair<Long, FindingKind>>()
        fun visit(event: Long, access: ResourceAccess) {
            pending.visit(event, access, site) { _, id, kind -> findings.add(id to kind) }
        }
        visit(1, write)
        visit(2, read)
        visit(3, write)
        visit(4, write.copy(mode = AccessMode.BARRIER))
        visit(5, write)
        pending.finish { _, id, _ -> findings.add(id to FindingKind.UNCONSUMED) }
        assertEquals(listOf(3L to FindingKind.OVERWRITE, 5L to FindingKind.UNCONSUMED), findings)
    }

    @Test
    fun ignoresTransitionsOtherLayersAndUnusedBindings() {
        val result = graph(
            listOf(write), listOf(write.copy(region = region.copy(layer = 1))),
            listOf(write.copy(region = region.copy(mip = 1))), listOf(read.copy(mode = AccessMode.BARRIER)),
            listOf(read.copy(evidence = "bound")), listOf(read), listOf(write), listOf(read),
            listOf(write.copy(mode = AccessMode.INVALIDATE)), listOf(read),
        )
        assertEquals(listOf(1L, 7L), result.connections.map { it.version.writer?.event })
        assertTrue(result.connections.all { it.confidence == Confidence.VERIFIED })
        assertEquals(5, result.versions("a").size)
    }

    @Test
    fun followsCopiesAndReadModifyWriteWithoutTreatingStorageAsProof() {
        val result = graph(
            listOf(write), listOf(modify), listOf(read),
            listOf(read.copy(mode = AccessMode.SOURCE), write.copy(mode = AccessMode.DESTINATION, resource = "b")),
            listOf(read.copy(resource = "b")),
        )
        assertEquals(listOf(1L, 2L, 2L), result.connections.map { it.version.writer?.event })
        assertEquals(listOf(4L), result.connections.last().version.copies)
        assertTrue(result.connections.all { it.confidence == Confidence.PROBABLE })
    }

    @Test
    fun partialBufferWritesAndAliasConflicts() {
        val buffers = listOf(GpuResource("a", "Buffer"), GpuResource("b", "Buffer"))
        val whole = Region(size = 128)
        val upper = Region(offset = 64, size = 64)
        val result = graph(
            listOf(modify.copy(region = whole)), listOf(modify.copy(region = upper)),
            listOf(read.copy(region = Region(size = 64))), listOf(read.copy(region = upper)),
            listOf(read.copy(region = whole)), listOf(modify.copy(region = Region(size = 64))),
            listOf(read.copy(region = whole)), resources = buffers,
        )
        fun writers(event: Long) = result.connections.filter { it.consumer.event == event }.map { it.version.writer?.event }
        assertEquals(listOf(1L), writers(3))
        assertEquals(listOf(2L), writers(4))
        assertEquals(listOf(2L, 1L), writers(5))
        assertEquals(listOf(6L, 2L), writers(7))
        val shared = buffers.map { it.copy(allocations = listOf("heap")) }
        val aliased = graph(listOf(modify), listOf(modify.copy(resource = "b")), listOf(read), resources = shared)
        assertTrue(aliased.connections.isEmpty())
    }

    @Test
    fun reflectionWithoutDebugIsProbableAndNeverDisambiguatesIdenticalCandidates() {
        val generated = """
            [[vk::binding(2, 1)]] Texture2D<float4> input;
            [shader("compute")] void dispatch() {}
        """.trimIndent()
        val shader = compute.copy(sources = emptyList())
        val one = ShaderWorkspace(mapOf("generated.slang" to generated), "")
        assertEquals(Confidence.PROBABLE, one.match(shader, "").confidence)
        val ambiguous = ShaderWorkspace(mapOf("a/main.slang" to generated, "b/main.slang" to generated), "")
        assertEquals(Confidence.UNKNOWN, ambiguous.match(shader, "").confidence)
        val differentStage = shader.copy(stage = "Vertex")
        assertEquals(Confidence.UNKNOWN, one.match(differentStage, "").confidence)
        val stale = ShaderWorkspace(mapOf("compute.slang" to source + " ", "copy.slang" to source), "config")
        assertFalse(stale.match(compute, "config").current)
    }

    @Test
    fun requiresUnambiguousMappingAndTracksImportedRevisions() {
        val main = "import lib;\n$source"
        val lib = "struct Record {}"
        val shader = compute.copy(
            sourceIndex = 0,
            sources = listOf(DebugSource("/remote/src/main.slang", sourceDigest(main)), DebugSource("lib.slang", sourceDigest(lib))),
        )
        val files = mapOf("/local/src/main.slang" to main, "lib.slang" to lib)
        fun match(inputs: Map<String, String>, options: String = "current") =
            ShaderWorkspace(inputs, options).match(shader, "current")
        assertTrue(match(files).current)
        assertFalse(match(files, "new defines").current)
        assertFalse(match(files + ("lib.slang" to "$lib ")).current)
        assertEquals(Confidence.UNKNOWN, match(files + ("/copy/src/main.slang" to main)).confidence)
        assertEquals(Confidence.UNKNOWN, match(mapOf("main.slang" to source)).confidence)
        val artifact = ShaderWorkspace(emptyMap(), "", mapOf("generated.spv" to "exact"))
        val binary = artifact.match(compute.copy(binary = "exact", sources = emptyList()), "")
        assertEquals(Confidence.VERIFIED, binary.confidence)
        assertEquals(null, binary.source)
    }
}
