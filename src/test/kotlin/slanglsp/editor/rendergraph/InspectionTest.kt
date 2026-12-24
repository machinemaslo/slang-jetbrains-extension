package slanglsp.editor.rendergraph

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.runtime.layoutConflict
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.Dimensions
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.Texels
import slanglsp.renderdoc.TileSpec

@Tag("gpu")
@Tag("platform")
internal class InspectionTest {
    @Test
    fun frameSummaryCountsMeshDrawsAndSeparatesRayDispatches() {
        val frame = FrameAnalysis(events = listOf(
            FrameEvent(1, listOf("MeshDispatch")), FrameEvent(2, listOf("Drawcall", "Indirect")),
            FrameEvent(3, listOf("DispatchRay")), FrameEvent(4, listOf("Dispatch")),
        ))
        val report = FrameReport(frame, FrameGraph("capture", emptyMap(), emptyList()))
        assertEquals(2, report.draws)
        assertEquals(1, report.dispatches)
        assertEquals(1, report.rays)
    }

    @Test
    fun visibleBufferSamplesContinuePastEightAndSkipUnsupportedRequests() = runBlocking {
        val samples = BufferSamples()
        val previews = List(19) { index ->
            val access = ResourceAccess("b$index", AccessMode.READ, region = Region(size = 16))
            val version = NodeId.Version(access.resource, 0, access.region, 1)
            BufferPreview(FrameEdge(version, NodeId.Operation(1), access), null, 16)
        }
        val attempts = mutableListOf<String>()
        val published = mutableListOf<BufferPreview>()
        suspend fun load(visible: List<BufferPreview>) {
            samples.load(visible, { request ->
                attempts.add(request.resource)
                if (request.resource == "b2") throw RenderDocException(Failure.UNSUPPORTED)
                ByteArray(request.count)
            }) { preview, _ -> published.add(preview) }
        }
        load(previews)
        load(listOf(previews[2]))
        assertEquals(previews.map { it.link.access.resource }, attempts)
        assertEquals(previews - previews[2], published)
    }

    @Test
    fun reflectedBindingTypesUseTheShaderShapeAndOnlyKnownComponents() {
        val texture = Binding(kind = "read", resourceKind = "Texture", resourceType = "Texture2D", scalar = "Float", columns = 1)
        assertEquals("Texture2D<float>", texture.reflectedType())
        assertEquals("Texture2D<uint4>", texture.copy(scalar = "UInt", columns = 4).reflectedType())
        assertEquals("RWTexture2D<int>", texture.copy(kind = "storage", scalar = "SInt").reflectedType())
        assertEquals("Texture2D", texture.copy(scalar = "Unknown").reflectedType())
        assertEquals("Texture2D", texture.copy(columns = 0).reflectedType())
        assertNull(texture.copy(resourceType = "Unknown").reflectedType())
        assertNull(Binding(resourceKind = "Texture").reflectedType())
    }

    @Test
    fun graphFindingsRespectWritesAndStateDifferences() {
        val region = Region(mips = 1, layers = 1)
        val image = GpuResource("image", "Texture", width = 32, height = 32)
        val inventory = listOf(image, image.copy(id = "out", width = 16)).associateBy { it.id }
        val read = ResourceAccess("image", AccessMode.READ, region = region)
        val write = read.copy(resource = "out", mode = AccessMode.WRITE)
        val draw = FrameEvent(1, shaders = listOf("pixel"), pipeline = "pipeline", accesses = listOf(read, write))
        val notes = passObservations(listOf(draw, draw.copy(id = 2), draw.copy(id = 3, pipeline = "other")), inventory)
        assertEquals(4, notes.size)
        assertEquals(2L, notes.single { it.related != null }.event)
        val first = FrameEvent(4, accesses = listOf(write.copy(mode = AccessMode.SOURCE), read.copy(mode = AccessMode.DESTINATION)))
        val second = FrameEvent(6, accesses = listOf(read.copy(mode = AccessMode.SOURCE), write.copy(mode = AccessMode.DESTINATION)))
        assertEquals(6L, passObservations(listOf(first, second), inventory).single().event)
        val overwrite = FrameEvent(5, accesses = listOf(read.copy(mode = AccessMode.WRITE)))
        assertTrue(passObservations(listOf(first, overwrite, second), inventory).isEmpty())
        assertTrue(passObservations(listOf(first, second.copy(flags = listOf("Resolve"))), inventory).isEmpty())
        val unknown = first.copy(accesses = first.accesses + read.copy(mode = AccessMode.OTHER))
        assertTrue(passObservations(listOf(unknown, second), inventory).isEmpty())
        val shared = inventory.mapValues { it.value.copy(allocations = listOf("heap")) }
        assertTrue(passObservations(listOf(first, second), shared).isEmpty())
    }

    @Test
    fun repeatedTexturesRequireDistinctBindingsAndMatchingViews() {
        val read = ResourceAccess("image", AccessMode.READ, shader = "pixel", slot = 1, space = 0,
            region = Region(mips = 1, layers = 1))
        fun notes(other: ResourceAccess) = repeatedInputs(
            FrameEvent(42, accesses = listOf(read, other)), setOf("image"),
        )
        val second = read.copy(slot = 2)
        assertEquals(42L, notes(second).single().event)
        assertEquals(ReviewCategory.USAGE, notes(second).single().category)
        assertEquals(setOf(read, second), notes(second).single().accesses)
        assertEquals(1, notes(read.copy(element = 1)).size)
        assertTrue(notes(read).isEmpty())
        assertTrue(notes(second.copy(shader = "vertex")).isEmpty())
        assertTrue(notes(second.copy(mode = AccessMode.WRITE)).isEmpty())
        assertTrue(notes(second.copy(region = read.region.copy(mip = 1))).isEmpty())
        assertTrue(notes(second.copy(region = read.region.copy(layer = 1))).isEmpty())
        assertTrue(notes(second.copy(region = Region())).isEmpty())
        assertTrue(notes(second.copy(view = "other")).isEmpty())
    }

    @Test
    fun untypedFillUsesOnlyAnUnambiguousReaderAtTheActualBindingOffset() {
        val version = NodeId.Version("b", 1, Region(), 3)
        val fill = FrameEdge(NodeId.Operation(3), version, ResourceAccess("b", AccessMode.INVALIDATE, "Clear"))
        val access = ResourceAccess("b", AccessMode.READ, "PS_Constants", shader = "pixel", slot = 5, space = 2,
            region = Region(offset = 256, size = 128))
        val read = FrameEdge(version, NodeId.Operation(16), access)
        val graph = FrameGraph("capture", emptyMap(), listOf(fill, read))
        val edge = checkNotNull(graph.bindingEdge(version))
        assertEquals(read, edge)
        val binding = Binding(kind = "constant", stride = 32, fields = listOf(
            BufferField("exposure", 0, "Float"), BufferField("tint", 16, "Float", columns = 4),
        ))
        val preview = BufferPreview(edge, binding, 480)
        assertEquals(ReplayQuery(QueryKind.BUFFER, event = 16, before = true, resource = "b", offset = 256, count = 32),
            preview.request)
        val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        repeat(8) { bytes.putFloat(0.5f) }
        assertEquals(listOf("exposure = 0.5", "tint = 0.5, 0.5, 0.5, 0.5"), preview.sample(bytes.array()).map { it.text })
        val shared = FrameGraph("capture", emptyMap(), graph.edges + read.copy(to = NodeId.Operation(17)))
        assertEquals(fill, shared.bindingEdge(version))
    }

    @Test
    fun bufferSamplesRespectViewBoundariesAndConstantAlignment() {
        val region = Region(offset = 64, size = 256)
        val version = NodeId.Version("b", 1, region, 5)
        val edge = FrameEdge(version, NodeId.Operation(9), ResourceAccess("b", AccessMode.READ, region = region))
        val binding = Binding(kind = "constant", stride = 4, fields = listOf(BufferField("scale", 0, "Float")))
        val block = BufferPreview(edge, binding, 320)
        assertEquals(ReplayQuery(QueryKind.BUFFER, event = 9, before = true, resource = "b", offset = 64, count = 4),
            block.request)
        val bytes = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).array()
        assertEquals("scale = 0.25", block.sample(bytes).single().text)
        assertTrue(block.sample(ByteArray(3)).isEmpty())
        assertNull(BufferPreview(edge, binding, 319).request)
        assertTrue(binding.layoutConflict(edge.access.copy(region = region.copy(size = 3))))
        assertTrue(!binding.layoutConflict(edge.access.copy(stride = 16)))
        val conflict = BufferPreview(edge, binding.copy(offsets = mapOf("scale" to 4L)), 320)
        assertEquals("scale", conflict.invalidField)
        assertNull(conflict.request)
        val raw = BufferPreview(edge, null, 320)
        assertEquals(16, raw.request?.count)
        assertEquals(listOf(64L, 72L), raw.sample(bytes).map { it.offset })
        assertEquals("00 00 80 3e 00 00 00 00", raw.sample(bytes).first().text)
        val output = edge.copy(from = NodeId.Operation(5), to = version)
        val record = BufferPreview(output, binding.copy(kind = "storage"), 320)
        assertEquals(false, record.request?.before)
        assertEquals("[0].scale = 0.25", record.sample(bytes).single().text)
    }

    @Test
    fun bufferSlicesRespectAlignmentPageLimitsAndFinalPartialPages() {
        val region = Region(offset = 256, size = 65 * 32)
        val version = NodeId.Version("b", 1, region, 5)
        val link = FrameEdge(NodeId.Operation(5), version, ResourceAccess("b", AccessMode.WRITE, region = region))
        val binding = Binding(kind = "storage", stride = 32, fields = listOf(
            BufferField("last", 12, "UInt"), BufferField("first", 0, "SInt"),
        ))
        val view = BufferPreview(link, binding, 256 + region.size)
        val initial = BufferSlice(view, 0, raw = false, compare = true)
        val layout = checkNotNull(initial.layout)
        assertEquals(listOf(1, 0), layout.fieldOrder)
        assertEquals(listOf(4..11, 16..31), layout.padding)
        assertEquals(2048, checkNotNull(initial.request).count)
        assertTrue(initial.next)
        val last = BufferSlice(view, 1, raw = false, compare = true)
        assertEquals(64L, last.first)
        assertEquals(ReplayQuery(QueryKind.BUFFER, event = 5, resource = "b", offset = 2304, count = 32, compare = true),
            last.request)
        assertNull(BufferSlice(view, Long.MAX_VALUE, raw = false, compare = false).request)
        val raw = BufferSlice(view, 2, raw = true, compare = true)
        assertEquals(last.request?.copy(compare = false), raw.request)
        assertEquals(listOf("0x900", "01 ff"), hexRows(byteArrayOf(1, -1), 2304).single())
    }

    @Test
    fun computesTotalsOnlyWithValidReflectionAndNoOverflow() {
        val groups = Dimensions(32, 32, 1)
        assertEquals(65536L, groups.invocations(Dimensions(8, 8, 1)))
        assertNull(groups.invocations(null))
        assertNull(groups.invocations(Dimensions(8, 0, 1)))
        assertNull(Dimensions(0xffffffffL, 0xffffffffL, 1).invocations(Dimensions(2, 1, 1)))
    }

    @Test
    fun lazyArrayMatrixComparisonPreservesOffsetsAndJumps() {
        val field = BufferField("data[2].m", 0, "SInt", rows = 2, columns = 2, elements = 64,
            matrixStride = 8, arrayStride = 16)
        val binding = Binding(stride = 1024, fields = listOf(field))
        assertNull(bufferLayout(binding, 1024, 1025))
        val layout = checkNotNull(bufferLayout(binding, 1024, 1024))
        val values = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN).putInt(1020, -42)
        var jumped = ""
        var built = 0
        val record = BufferRecords(layout, values.array(), ByteArray(1024), 17).nodes("Test") { name ->
            built++
            ({ jumped = name })
        }.single()
        assertEquals(0, built)
        fun InspectorNode.child(index: Int): InspectorNode {
            assertTrue(index < childCount)
            return getChildAt(index) as InspectorNode
        }
        val array = record.child(0).child(0).child(0)
        assertEquals(1, built)
        assertEquals(64, array.childCount)
        val last = array.child(63).child(1)
        assertEquals("[1]  0, 0 → -42", last.toString())
        checkNotNull(last.activate).invoke()
        assertEquals(field.name, jumped)
    }

    @Test
    fun sourceCoordinatesExcludeLetterboxingAndRespectPan() {
        val view = ImageTransform(64, 32, 2.5, 8.0, -5.0)
        assertNull(view.texel(7, 0))
        assertEquals(0 to 2, view.texel(8, 0))
        assertEquals(63 to 31, view.texel(167, 74))
        assertNull(view.texel(168, 74))
    }

    @Test
    fun invalidValuesAndDifferenceAreMeasuredBeforeMapping() = runBlocking {
        fun floats(vararg values: Float): Texels {
            val bytes = ByteBuffer.allocate(4 * values.size).order(ByteOrder.LITTLE_ENDIAN)
            values.forEach(bytes::putFloat)
            return Texels(TileSpec(values.size, 1, 1, 4, "Float"), bytes.array())
        }
        val current = floats(0.25f, Float.NaN, Float.NEGATIVE_INFINITY, 1.5f)
        val result = renderTile(current, null, Mapping(exposure = 1.0, markInvalid = true))
        assertEquals(0, renderTile(current, null, Mapping(), histogram = false).statistics.bins.sum())
        assertEquals(0.25, result.statistics.low)
        assertEquals(1.5, result.statistics.high)
        assertEquals(2, result.statistics.invalid)
        assertEquals(1, result.statistics.firstInvalid)
        assertEquals(10 to 13, result.statistics.invalidPixel(ReplayQuery(QueryKind.TEXELS, x = 7, y = 13, step = 3), 4))
        assertEquals(2, result.statistics.bins.sum())
        assertEquals(0xff00ff, result.current.getRGB(1, 0) and 0xffffff)
        assertEquals(0x808080, result.current.getRGB(0, 0) and 0xffffff)
        val difference = renderTile(floats(0.25f, 1f), floats(0.75f, 1f), Mapping(mode = CompareMode.DIFFERENCE))
        assertEquals(1, difference.statistics.changed)
        assertEquals(0x808080, difference.current.getRGB(0, 0) and 0xffffff)
        assertEquals(0, difference.current.getRGB(1, 0) and 0xffffff)
        val unchanged = floats(0.25f, 0.25f)
        val wipe = renderTile(unchanged, unchanged, Mapping(mode = CompareMode.WIPE))
        assertTrue(wipe.statistics.constant)
        assertEquals(0, wipe.statistics.changed)
        assertEquals(wipe.current.getRGB(1, 0), checkNotNull(wipe.prior).getRGB(1, 0))
    }

    @Test
    fun numericViewsRespectComponentOrderAndIntegerPrecision() {
        val color = Texels(TileSpec(1, 1, 4, 1, "UNormSRGB", bgra = true), byteArrayOf(0, 0, -128, -128))
        assertEquals(0.21586, color.value(0, 0), 0.00001)
        assertEquals(0.0, color.value(0, 2))
        assertEquals(128.0 / 255.0, color.value(0, 3))
        val ids = Texels(TileSpec(1, 1, 1, 4, "UInt"), ByteArray(4) { -1 })
        assertEquals(4294967295.0, ids.value(0, 0))
        assertEquals(-1.0, Texels(TileSpec(1, 1, 1, 4, "SInt"), ByteArray(4) { -1 }).value(0, 0))
        assertEquals(1.0, Texels(TileSpec(1, 1, 1, 2, "Depth"), ByteArray(2) { -1 }).value(0, 0))
    }

    @Test
    fun matrixStrideAndLayoutAmbiguity() {
        val member = BufferField("transform", 0, "SInt", rows = 2, columns = 2, matrixStride = 16, rowMajor = false)
        val reflected = Binding(stride = 32, fields = listOf(member))
        val layout = checkNotNull(bufferLayout(reflected, 32, 64))
        val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(0, 1).putInt(4, 3).putInt(16, 2).putInt(20, 4)
        assertEquals(listOf("9", "1, 2, 3, 4"), layout.decode(bytes.array(), 9).single())
        val after = bytes.array().clone()
        after[8] = 5 // Padding is not a field change.
        assertEquals(layout.decode(bytes.array(), 9), layout.compare(bytes.array(), after, 9))
        after[16] = 7
        assertEquals(listOf("9", "1, 2, 3, 4 → 1, 7, 3, 4"), layout.compare(bytes.array(), after, 9).single())
        assertNull(bufferLayout(reflected.copy(fields = listOf(member, member)), 32, 64))
        assertNull(bufferLayout(reflected.copy(fields = emptyList()), 32, 64))
        assertNull(bufferLayout(reflected, 16, 64))
    }

    @Test
    fun allocationsAndVersionsAreNotDoubleCounted() {
        val memory = FrameMemory(FrameAnalysis(
            resources = listOf(
                GpuResource("a", "Buffer", size = 8, allocations = listOf("heap")),
                GpuResource("b", "Buffer", size = 16, allocations = listOf("heap")),
                GpuResource("heap", "Memory", size = 32),
            ),
            events = listOf(
                FrameEvent(4, accesses = listOf(ResourceAccess("a"))),
                FrameEvent(17, accesses = listOf(ResourceAccess("a"), ResourceAccess("b"))),
            ),
        ))
        assertEquals(24L, memory.logical)
        assertEquals(32L, memory.knownBytes)
        assertEquals(4L, memory.intervals.first().first)
        assertEquals(17L, memory.intervals.first().last)
    }
}
