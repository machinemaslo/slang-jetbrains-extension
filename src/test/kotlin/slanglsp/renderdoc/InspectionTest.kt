package slanglsp.renderdoc

import java.awt.Point
import java.awt.Rectangle
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.editor.navigation.gpu.BufferRecords
import slanglsp.editor.navigation.gpu.RecordTree
import slanglsp.editor.navigation.gpu.RecordWindow
import slanglsp.editor.navigation.gpu.TextureView
import slanglsp.editor.navigation.gpu.bufferLayout
import slanglsp.editor.navigation.gpu.display

@Tag("gpu")
@Tag("fast")
internal class InspectionTest {
    @Test
    fun windowsAreAlignedAndNeverReadPastTheDescriptor() {
        val length = 48L * 1_000_000
        val window = RecordWindow(length, 48, 1364)
        assertEquals(0L, window.first)
        assertEquals(65520, window.bytes)
        assertEquals(1365L, RecordWindow(length, 48, 1365).first)
        val last = RecordWindow(length, 48, 999999)
        assertEquals(length, last.first * 48 + last.bytes)
        assertEquals(65536, RecordWindow(Long.MAX_VALUE, 65536, 1).bytes)
    }

    @Test
    fun changesIgnorePaddingAndKeepTheSelectedRecordInABoundedTree() {
        val layout = checkNotNull(bufferLayout(Binding(stride = 8, fields = listOf(
            BufferField("tile.weight", 0, "UInt"), BufferField("tile.id", 4, "UByte"),
        )), 8, 8000))
        val bytes = ByteArray(8000)
        val prior = bytes.copyOf()
        bytes[65 * 8] = 1
        bytes[65 * 8 + 6] = 1
        val records = BufferRecords(layout, bytes, prior, 4096)
        val tree = RecordTree(records, 65, true)
        layout.fields.forEachIndexed { i, field -> tree.add(i, field, records.field(65, i)) }
        assertEquals(4161L, tree.record(tree.row))
        val root = tree.finish()
        assertEquals(64, root.childCount)
        val branch = root.getChildAt(tree.row).getChildAt(0)
        assertEquals("tile", branch.toString())
        assertEquals(1, branch.childCount)
        assertTrue("0 → 1" in branch.getChildAt(0).toString())
    }

    @Test
    fun matrixArraysFollowReflectedColumnAndArrayStrides() {
        val field = BufferField("nested.transform", 0, "UByte", rows = 2, columns = 2, elements = 2,
            arrayStride = 8, matrixStride = 3, rowMajor = false)
        val layout = checkNotNull(bufferLayout(Binding(stride = 16, fields = listOf(field)), 16, 16))
        val records = BufferRecords(layout, ByteArray(16) { it.toByte() }, null, 0)
        val tree = RecordTree(records, 0, false)
        tree.add(0, field, records.field(0, 0))
        val matrices = tree.finish().getChildAt(0).getChildAt(0).getChildAt(0)
        assertEquals("transform", matrices.toString())
        assertEquals("[1]  =  9, 12", matrices.getChildAt(1).getChildAt(1).toString())
    }

    @Test
    fun displayClampingNeverChangesNumericPicksOrTileOrigins() = runBlocking {
        val raw = Texels(TileSpec(2, 1, 1, 1, "UInt"), byteArrayOf(1, 77))
        val image = raw.display(0)
        val view = TextureView(image, 2, 1, 400, 91, raw)
        val bounds = Rectangle(10, 5, 16, 8)
        assertNull(view.point(bounds, Point(26, 5)))
        assertNull(view.values(Point(399, 91)))
        assertEquals(Point(400, 91), view.point(bounds, Point(17, 9)))
        val point = checkNotNull(view.point(bounds, Point(25, 12)))
        assertEquals(Point(401, 91), point)
        assertTrue("77.0" in checkNotNull(view.values(point)))
        assertEquals(image.getRGB(0, 0), image.getRGB(1, 0))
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
