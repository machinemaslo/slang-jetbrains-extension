package slanglsp.editor.rendergraph

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayData
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ReplayRow
import slanglsp.renderdoc.Texels
import slanglsp.renderdoc.TileSpec

@Tag("gpu")
@Tag("platform")
internal class TextureInspectionTest {
    private val image = ImageRequest("out", 8, false, 0, 0)
    private val inspection = Inspection(
        GpuResource("out", "Texture", width = 4096, height = 2048, format = "RGBA32_FLOAT"),
        Region(), image, partial = false, issue = null, comparable = true,
    )
    private val display = TextureDisplay(ReplayQuery(QueryKind.TEXELS, image), Mapping(), histogram = false)

    private fun tile(vararg channels: Float): Texels {
        val bytes = ByteBuffer.allocate(4 * channels.size).order(ByteOrder.LITTLE_ENDIAN)
        channels.forEach(bytes::putFloat)
        return Texels(TileSpec(channels.size / 4, 1, 4, 4, "Float"), bytes.array())
    }

    @Test
    fun viewportZoomKeepsThePointerAnchoredAndClampsTheRequestedTile() {
        val viewport = TextureViewport()
        viewport.reset(inspection, image)
        assertEquals(4, viewport.query(image, 800, 600, CompareMode.CURRENT).step)
        val before = viewport.transform(800, 600).texel(330, 215)
        viewport.zoomAt(800, 600, 330, 215, -10.0)
        assertEquals(before, viewport.transform(800, 600).texel(330, 215))
        viewport.pan(-9000, 9000)
        val request = viewport.query(image, 800, 600, CompareMode.WIPE)
        assertEquals(ReplayQuery(QueryKind.TEXELS, image, x = 3072, compare = true), request)
        val mip = image.copy(mip = 2)
        viewport.reset(inspection, mip)
        assertEquals(1024, viewport.width)
        assertEquals(512, viewport.height)
        assertEquals(ReplayQuery(QueryKind.TEXELS, mip), viewport.query(mip, 800, 600, CompareMode.CURRENT))
    }

    @Test
    fun statisticsMatchTheViewerIncludingHiddenChannelsAndInvalidPixels() = runBlocking {
        val current = tile(1f, 0f, 2f, -5f, 1f, Float.NaN, Float.POSITIVE_INFINITY, 7f)
        val prior = tile(1f, 0f, 2f, 0f, 1f, 0f, 3f, 7f)
        val stats = textureStatistics(current, prior)
        val rendered = renderTile(current, prior, Mapping(channels = 1, mode = CompareMode.DIFFERENCE)).statistics
        assertEquals(-5.0, stats.low)
        assertEquals(7.0, stats.high)
        assertArrayEquals(rendered.minima, stats.minima)
        assertArrayEquals(rendered.maxima, stats.maxima)
        assertEquals(1, stats.invalid)
        assertEquals(1, stats.firstInvalid)
        assertEquals(2, stats.changed)
        assertEquals(0, stats.bins.sum())
        assertEquals(0, textureStatistics(current, null).changed)
    }

    @Test
    fun scanSkipsUnsupportedViewsAndRequiresCompatibleFingerprints() = runBlocking {
        val ids = List(5) { NodeId.Version("out", it + 1, Region(), it + 1L) }
        val targets = ids.associateWith { id ->
            inspection.copy(
                request = image.copy(event = id.event, component = if (id.event == 3L) "UInt" else "Float"),
                issue = ImageIssue.DISCARD.takeIf { id.event == 4L },
            )
        }
        val requests = mutableListOf<Long>()
        val progress = mutableListOf<Int>()
        val invalid = tile(0f, 1f, 2f, 3f, 1f, 2f, 3f, Float.NaN)
        val names: Map<NodeId, String> = ids.associateWith { image.resource }
        val result = scanTextures(targets, names, { request ->
            val event = checkNotNull(request.image).event
            requests.add(event)
            assertTrue(request.fingerprint)
            assertEquals(8, request.step)
            if (event == 5L) throw RenderDocException(Failure.UNSUPPORTED)
            ReplayData(emptyList(), invalid, sliceDigest = "same")
        }) { index, total ->
            assertEquals(5, total)
            progress.add(index)
        }
        assertEquals(listOf(1L, 2L, 3L, 5L), requests)
        assertEquals((1..5).toList(), progress)
        assertEquals(3, result.completed)
        assertEquals(2, result.skipped)
        val duplicates = result.findings.filter { it.related != null }
        assertEquals(listOf(ids[1] to ids[0], ids[0] to ids[1]), duplicates.map { it.version to it.related })
        assertEquals(List(3) { 8 to 0 }, result.findings.mapNotNull { it.pixel })
    }

    @Test
    fun repaintReusesTheRasterAndMappingChangesReuseTheTexels() = runBlocking {
        var queries = 0
        val controller = TextureRequests(this) {
            queries++
            ReplayData(emptyList(), tile(0f, 1f, 2f, 3f))
        }
        suspend fun load(request: TextureDisplay): TextureFrame {
            val result = CompletableDeferred<TextureFrame>()
            controller.render(request, {}) { result.complete(it) }
            return withTimeout(5.seconds) { result.await() }
        }
        val first = load(display)
        assertSame(first, load(display))
        val next = load(display.copy(mapping = Mapping(exposure = 1.0)))
        assertSame(first.data, next.data)
        assertEquals(1, queries)
        val samples = mutableListOf<String>()
        controller.pick(image, 0 to 0) { samples.add(it) }
        assertEquals(listOf("(0, 0)  Float  0.0, 1.0, 2.0, 3.0"), samples)
        assertNull(next.sample(image.copy(sample = 1), 0, 0))
        assertNull(next.sample(image, 1, 0))
        val fallback = load(TextureDisplay(display.query.copy(compare = true), Mapping(mode = CompareMode.WIPE), false))
        assertEquals(display, fallback.display)
        assertSame(fallback, load(display))
        assertEquals(2, queries)
        controller.reset()
        assertFalse(controller.started)
        load(display)
        assertEquals(3, queries)
    }

    @Test
    fun sampledWipePicksTheRequestedSideAndCancelsStaleValues() = runBlocking {
        val prior = image.copy(before = true)
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<String>()
        val queries = mutableListOf<ReplayQuery>()
        val controller = TextureRequests(this) { query ->
            queries.add(query)
            when (query.image) {
                prior -> {
                    started.complete(Unit)
                    awaitCancellation()
                }
                else -> ReplayData(listOf(ReplayRow(image.event, listOf("after"))))
            }
        }
        val target = 34 to 19
        val values = mutableListOf<String>()
        controller.pick(prior, target) { values.add(it) }
        withTimeout(5.seconds) { started.await() }
        controller.pick(image, target) {
            values.add(it)
            if (it.endsWith("after")) finished.complete(it)
        }
        assertEquals("(34, 19)  after", withTimeout(5.seconds) { finished.await() })
        assertEquals(listOf(prior, image).map { ReplayQuery(QueryKind.PICK, it, x = 34, y = 19) }, queries)
        assertEquals(listOf("(34, 19)  ", "(34, 19)  ", "(34, 19)  after"), values)
    }

    @Test
    fun cancelledRequestsCannotPublishLateResults() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val controller = TextureRequests(this) {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                finished.complete(Unit)
                throw RenderDocException(Failure.CHANGED)
            }
        }
        val messages = mutableListOf<String>()
        controller.render(display, { messages.add(it) }) { error("Replaced tile published") }
        withTimeout(5.seconds) { entered.await() }
        messages.clear()
        controller.reset()
        withTimeout(5.seconds) { finished.await() }
        assertTrue(messages.isEmpty())
    }
}
