package slanglsp.renderdoc

import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.editor.navigation.gpu.BufferRecords
import slanglsp.editor.navigation.gpu.bufferLayout
import slanglsp.editor.navigation.gpu.matchingDraw

@Tag("gpu")
@Tag("fast")
internal class InspectionTest {
    @Test
    fun changesIgnorePadding() {
        val layout = checkNotNull(bufferLayout(Binding(stride = 8, fields = listOf(
            BufferField("tile.weight", 0, "UInt"), BufferField("tile.id", 4, "UByte"),
        )), 8, 8000))
        val bytes = ByteArray(8000)
        val prior = bytes.copyOf()
        bytes[65 * 8] = 1
        bytes[65 * 8 + 6] = 1
        val records = BufferRecords(layout, bytes, prior, 4096)
        assertEquals(true, records.changed(65, 0))
        assertEquals(false, records.changed(65, 1))
        assertEquals("0 → 1", records.field(65, 0))
        assertEquals(3L, layout.segments.single { it.name == null }.size)
    }

    @Test
    fun matrixArraysFollowReflectedColumnAndArrayStrides() {
        val field = BufferField("nested.transform", 0, "UByte", rows = 2, columns = 2, elements = 2,
            arrayStride = 8, matrixStride = 3, rowMajor = false)
        val layout = checkNotNull(bufferLayout(Binding(stride = 16, fields = listOf(field)), 16, 16))
        val records = BufferRecords(layout, ByteArray(16) { it.toByte() }, null, 0)
        assertEquals("0, 3, 1, 4, 8, 11, 9, 12", records.field(0, 0))
    }

    @Test
    fun comparesOnlyUniqueDrawsAcrossReorderedCaptures() = runBlocking {
        val shader = ShaderModule(stage = "Pixel", entry = "main", sources = listOf(DebugSource("a.slang", "original")))
        val draw = FrameEvent(24, shaders = listOf("a"))
        val first = FrameAnalysis(shaders = mapOf("a" to shader), events = listOf(draw))
        val moved = draw.copy(id = 33)
        val next = first.copy(events = listOf(moved))
        assertSame(moved, matchingDraw(first, draw, next))
        val ambiguous = first.copy(events = listOf(draw, moved))
        assertNull(matchingDraw(first, draw, ambiguous))
        assertNull(matchingDraw(ambiguous, draw, first))
        assertNull(matchingDraw(first, draw, first.copy(events = listOf(draw.copy(marker = "Other")))))
    }

    @Test
    fun cacheCoalescesMissesSeparatesRevisionsAndNeverReusesMeasurements() = runBlocking {
        val cache = DetailCache()
        val host = RenderDocInstallation(ReplayHost(Path.of("worker"), true), "1", null, null,
            emptySet(), emptySet(), emptyList(), true)
        val revision = CaptureRevision("capture", null, 32, "1")
        val pick = ReplayQuery(QueryKind.PICK, ImageRequest("image", 1, false, 0, 0))
        val ready = CompletableDeferred<Unit>()
        var calls = 0
        suspend fun read(query: ReplayQuery = pick, current: CaptureRevision = revision) =
            cache.load(current, "digest", host, query) {
                calls++
                ready.await()
                ReplayData(emptyList())
            }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { read() }
        cancelled.cancelAndJoin()
        val first = async(start = CoroutineStart.UNDISPATCHED) { read() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { read() }
        ready.complete(Unit)
        assertSame(first.await(), second.await())
        assertEquals(2, calls)
        read(current = revision.copy(modified = "2"))
        read(pick.copy(x = 1))
        repeat(2) { read(ReplayQuery(QueryKind.MEASURE)) }
        assertEquals(6, calls)
        cache.clear()
        read()
        assertEquals(7, calls)
    }
}
