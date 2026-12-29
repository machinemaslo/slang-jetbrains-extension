package slanglsp.renderdoc

import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Tag("gpu")
@Tag("platform")
@Tag("gpuFaultTest")
internal class PreviewStoreTest {
    private val digest = "a".repeat(64)
    private val item = ImageRequest("target", 10, false, 1, 2)
    private val preview = Preview(BufferedImage(5, 3, BufferedImage.TYPE_INT_RGB).apply {
        setRGB(3, 1, 0x7f23de)
    })

    @Test
    fun coalescesOverlappingTabsAndPersistsOnlyThumbnails(@TempDir temp: Path) = runBlocking {
        val store = PreviewStore(temp)
        val gate = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            store.load(digest, "vk", listOf(item), true) {
                gate.await()
                listOf(preview)
            }
        }
        val large = item.copy(large = true)
        val other = async(start = CoroutineStart.UNDISPATCHED) {
            store.load(digest, "vk", listOf(item, large), true) {
                assertEquals(listOf(large), it)
                listOf(preview)
            }
        }
        gate.complete(Unit)
        assertSame(first.await()[item], other.await()[item])
        store.releaseMemory()
        store.load(digest, "vk", listOf(item, large), true) {
            assertEquals(listOf(large), it)
            listOf(preview)
        }
        val reopened = PreviewStore(temp)
        val before = item.copy(before = true)
        val result = reopened.load(digest, "vk", listOf(item, large, before), true) {
            assertEquals(listOf(large, before), it)
            listOf(preview, preview)
        }
        assertEquals(0x7f23de, result.getValue(item).image!!.getRGB(3, 1) and 0xffffff)
        reopened.clear(digest)
        assertEquals(0, temp.toFile().listFiles()!!.size)
    }

    @Test
    fun cancellationReleasesBatchWithoutCachingFailure(@TempDir temp: Path) = runBlocking {
        val store = PreviewStore(temp)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            store.load(digest, "vk", listOf(item), false) { awaitCancellation() }
        }
        job.cancelAndJoin()
        val retry = store.load(digest, "vk", listOf(item), false) { listOf(preview) }
        assertSame(preview, retry[item])
        assertEquals(0, temp.toFile().listFiles()!!.size)
    }

    @Test
    fun coldDebounceDoesNotBlockAnotherTabOrDelayWarmHits(@TempDir temp: Path) = runBlocking {
        val store = PreviewStore(temp)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            store.load(digest, "vk", listOf(item), false, 1.minutes) { error("Cancelled viewport") }
        }
        try {
            withTimeout(5.seconds) {
                store.load(digest, "vk", listOf(item), false) { listOf(preview) }
                val hit = store.load(digest, "vk", listOf(item), false, 1.minutes) { error("Warm worker") }
                assertSame(preview, hit[item])
            }
        } finally {
            pending.cancelAndJoin()
        }
    }

    @Test
    fun rejectsOversizedAndTruncatedPayloads(@TempDir temp: Path) {
        val reply = """{"protocol":1,"data":{"images":1,"statuses":["ok"]}}""".encodeToByteArray()
        for (width in listOf(1, Int.MAX_VALUE)) {
            Files.write(temp.resolve("0.rgb"), ByteBuffer.allocate(12).putInt(width).putInt(1).putInt(1).array())
            val error = assertThrows(RenderDocException::class.java) {
                RenderDocOperation.Images(listOf(item)).reply(reply, temp)
            }
            assertEquals(Failure.PROTOCOL, error.reason)
        }
    }
}
