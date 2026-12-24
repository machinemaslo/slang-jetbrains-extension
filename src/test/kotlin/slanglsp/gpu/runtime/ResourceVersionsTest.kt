package slanglsp.gpu.runtime

import slanglsp.analysis.sourceDigest
import slanglsp.gpu.model.Confidence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.editor.rendergraph.GraphCode
import slanglsp.editor.rendergraph.ImageIssue
import slanglsp.editor.rendergraph.Inspections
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
import slanglsp.renderdoc.TransferArea

@Tag("gpu")
@Tag("platform")
internal class ResourceVersionsTest {
    @Test
    fun registerReflectionRequiresTheCorrectClassAndSpace() {
        val source = ShaderSource("pass.slang", "RWStructuredBuffer<uint> output : register(u0, space2);")
        fun matches(kind: String, space: Long) = source.reflects(
            ShaderModule(encoding = "DXIL", bindings = listOf(Binding(kind, "output", space, 0))),
        )
        assertTrue(matches("storage", 2))
        assertFalse(matches("read", 2))
        assertFalse(matches("storage", 0))
    }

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
            events = events.mapIndexed { i, accesses ->
                val command = if (accesses.any { it.evidence == "Clear" && it.area != null }) "vkCmdClearAttachments" else ""
                FrameEvent(i + 1L, accesses = accesses, command = command)
            },
        )
        return ResourceVersions(
            CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
                null, null, 0, 0, emptySet(), false, frame,
            ), workspace, "config",
        )
    }

    @Test
    fun unresolvedDeclarationsAreCachedPerSourceAndOffset() {
        var lookups = 0
        val sources = object : Map<String, String> by emptyMap() {
            override fun get(key: String): String? {
                lookups++
                return null
            }
        }
        val runtime = RuntimeFragment(
            "capture", 0, graph(), emptySet(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), reviewSources = sources,
        )
        val code = GraphCode(runtime)
        repeat(3) {
            assertEquals(null, code.declaration("a.slang", 4))
            assertEquals(null, code.declaration("a.slang", 8))
            assertEquals(null, code.declaration("b.slang", 4))
        }
        assertEquals(3, lookups)
    }

    @Test
    fun uniqueHistoryAgreesWithAllContributorsAcrossOverwritesAndSlices() {
        val partial = write.copy(partial = true)
        val other = write.copy(region = region.copy(layer = 1))
        val versions = graph(
            listOf(write), listOf(other), listOf(partial), listOf(partial), listOf(write),
            listOf(write.copy(evidence = "Discard", mode = AccessMode.INVALIDATE)),
            resources = listOf(GpuResource("a", "Texture", width = 256, height = 256, layers = 2, mips = 1)),
        )
        for (access in listOf(write, other, write.copy(region = region.copy(layers = 2)))) {
            for (event in 1L..7L) {
                assertEquals(versions.reachingBefore(access, event).singleOrNull(), versions.uniqueBefore(access, event))
            }
        }
        assertEquals(listOf(4L, 3L, 1L), versions.reachingBefore(write, 5).map { it.event })
        assertEquals(5L, versions.uniqueBefore(write, 6)?.event)
        val cards = Inspections(frameGraph(versions), versions).cards
        assertTrue(cards.getValue(NodeId.Version("a", 3, region, 3)).comparable)
        assertFalse(cards.getValue(NodeId.Version("a", 4, region, 4)).comparable)
    }

    @Test
    fun unblendedDrawsRetainEarlierWritersWithoutProvingAnOverwrite() {
        val draw = write.copy(partial = true, directColor = true)
        val versions = graph(listOf(draw), listOf(read), listOf(draw), listOf(read))
        assertEquals(Confidence.VERIFIED, versions.connections.first().confidence)
        val later = versions.connections.filter { it.consumer.event == 4L }
        assertEquals(listOf(3L, 1L), later.map { it.version.event })
        assertTrue(later.all { it.confidence == Confidence.PROBABLE })
        assertEquals(null, versions.uniqueBefore(read, 4))

        val discard = ResourceAccess("a", AccessMode.INVALIDATE, "Discard")
        val reset = graph(listOf(draw), listOf(discard), listOf(draw), listOf(read))
        assertEquals(discard, reset.uniqueBefore(read, 3)?.writeAccess)
        assertEquals(3L, reset.uniqueBefore(read, 4)?.event)
        assertEquals(Confidence.VERIFIED, reset.connections.single().confidence)

        val pending = PendingOutputs()
        pending.visit(1, draw, true)
        pending.visit(2, draw, true)
        assertEquals(listOf(OutputObservation(2, draw)), pending.finish())
        pending.visit(3, read, false)
        assertTrue(pending.finish().isEmpty())
    }

    @Test
    fun partialClearRetainsTheLastVisibleWriteWithoutBecomingAShaderRead() {
        val clear = ResourceAccess("a", AccessMode.INVALIDATE, "Clear", region = region, partial = true,
            area = TransferArea(2, 4, 8, 8), aspect = "color")
        val discard = ResourceAccess("a", AccessMode.INVALIDATE, "Discard")
        val history = graph(listOf(write), listOf(clear), listOf(read), listOf(discard), listOf(read))
        val diagram = frameGraph(history)
        val first = NodeId.Version("a", 1, region, 1)
        val second = NodeId.Version("a", 2, region, 2)
        assertEquals(first, diagram.preserved.single().from)
        assertEquals(NodeId.Operation(2), diagram.preserved.single().to)
        assertTrue(diagram.incoming[NodeId.Operation(2)].isNullOrEmpty())
        assertEquals(second, diagram.incoming.getValue(NodeId.Operation(3)).single().from)
        assertEquals(Confidence.PROBABLE, diagram.incoming.getValue(NodeId.Operation(3)).single().confidence)
        assertEquals(0, (diagram.incoming.getValue(NodeId.Operation(5)).single().from as NodeId.Version).generation)
        assertEquals(0, (frameGraph(history, false).incoming.getValue(NodeId.Operation(3)).single().from as NodeId.Version).generation)
        assertTrue(frameGraph(graph(listOf(write), listOf(discard), listOf(clear))).preserved.isEmpty())
        for (other in listOf(clear.copy(area = null), clear.copy(partial = false), clear.copy(aspect = "depth"),
            clear.copy(region = region.copy(layer = 1)))) {
            assertTrue(frameGraph(graph(listOf(write), listOf(other))).preserved.isEmpty())
        }
    }

    @Test
    fun previewPositionsDistinguishInitialReadModifyWriteAndDiscard() {
        val texture = GpuResource("a", "Texture", width = 64, height = 64, layers = 1, mips = 1)
        val versions = graph(
            listOf(read), listOf(write), listOf(modify.copy(view = "storage")),
            listOf(ResourceAccess("a", AccessMode.INVALIDATE, "Discard", region = region)),
            listOf(read), resources = listOf(texture),
        )
        val diagram = frameGraph(versions)
        val previews = Inspections(diagram, versions)
        val external = previews.cards.getValue(NodeId.Version("a", 0, region, 1))
        assertTrue(external.request.before)
        assertEquals(1L, external.request.event)
        val input = diagram.incoming.getValue(NodeId.Operation(3)).single()
        val before = previews.edges.getValue(input).request
        val after = previews.cards.getValue(NodeId.Version("a", 2, region, 3)).request
        assertEquals("storage", before.view)
        assertTrue(before.before)
        assertEquals(after, before.copy(before = false))
        assertEquals(2L, previews.cards.getValue(input.from as NodeId.Version).request.event)
        assertEquals(ImageIssue.DISCARD, previews.cards.getValue(NodeId.Version("a", 0, region, 5)).issue)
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
        assertEquals(Confidence.UNKNOWN, workspace.match(missing, "config").confidence)
        assertEquals(Confidence.VERIFIED, workspace.match(compute, "config").confidence)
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
        pending.visit(1, write, true)
        pending.visit(2, read, false)
        pending.visit(3, write, true)
        pending.visit(4, write.copy(mode = AccessMode.BARRIER), false)
        pending.visit(5, write, true)
        assertEquals(listOf(OutputObservation(3, write, 5), OutputObservation(5, write)), pending.finish())
        pending.visit(6, write.copy(partial = true), true)
        pending.visit(7, write, true)
        pending.visit(8, write.copy(region = Region()), true)
        pending.visit(9, write, true)
        pending.visit(10, write.copy(mode = AccessMode.OTHER, evidence = "Present"), false)
        pending.visit(11, write, false)
        assertEquals(listOf(OutputObservation(3, write, 5)), pending.finish())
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
        val stale = ShaderWorkspace(mapOf("compute.slang" to "$source ", "copy.slang" to source), "config")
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
