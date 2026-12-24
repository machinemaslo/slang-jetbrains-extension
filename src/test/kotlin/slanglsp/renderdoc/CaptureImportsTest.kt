package slanglsp.renderdoc

import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Tag("gpu")
@Tag("platform")
internal class CaptureImportsTest {
    @Test
    fun sessionOnlyCacheEvictsAndClearsWithoutDeletingCaptures(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val file = temp.resolve("cache")
        val first = Files.writeString(temp.resolve("first.rdc"), "a")
        val second = Files.writeString(temp.resolve("second.rdc"), "b")
        val options = GpuPreferences.State()
        val imports = CaptureImports(this, file, { options }, ::metadata)
        imports.inspect(first)
        imports.inspect(second)
        options.capacity = 1
        options.retain = false
        imports.configure(false)
        assertTrue(Files.notExists(file))
        assertNull(imports.cached(first))
        assertEquals(metadata(second), imports.cached(second)?.metadata)
        imports.configure(true)
        assertNull(imports.cached(second))
        assertEquals("b", Files.readString(second))
    }

    @Test
    fun restartCopiesAndFingerprintCollisions(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val cache = temp.resolve("cache")
        val path = Files.write(temp.resolve("first.rdc"), ByteArray(16384))
        val first = CaptureImports(this, cache, ::metadata).inspect(path)
        val reopened = CaptureImports(this, cache) { error("unexpected replay") }
        assertEquals(first, reopened.inspect(path))
        val copy = Files.copy(path, temp.resolve("second.rdc"))
        assertEquals(first.metadata, reopened.inspect(copy).metadata)
        val collision = Files.write(temp.resolve("third.rdc"), ByteArray(16384).apply { this[8192] = 1 })
        val next = CaptureImports(this, cache, ::metadata)
        assertNotEquals(first.metadata.sha256, next.inspect(collision).metadata.sha256)
        Files.writeString(path, "changed")
        assertNotEquals(first.metadata.sha256, next.inspect(path).metadata.sha256)
        Files.writeString(cache, "corrupt")
        assertEquals(first.metadata, CaptureImports(this, cache, ::metadata).inspect(copy).metadata)
    }

    @Test
    fun explicitReanalysisBypassesCacheAndRejectsChangedDiscovery(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val calls = AtomicInteger()
        val imports = CaptureImports(this, temp.resolve("cache")) {
            calls.incrementAndGet()
            metadata(it)
        }
        val path = Files.writeString(temp.resolve("file.rdc"), "frame")
        val first = imports.inspect(path)
        assertEquals(first, imports.inspect(path))
        assertEquals(first, imports.inspect(path, refresh = true))
        Files.writeString(path, "replacement")
        val failure = runCatching { imports.inspect(path, expected = first.revision) }.exceptionOrNull()
        assertEquals(Failure.CHANGED, (failure as RenderDocException).reason)
        assertEquals(2, calls.get())
    }

    @Test
    fun sharesOneReplayAndCancelsOnlyAfterLastSubscriberLeaves(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val path = Files.writeString(temp.resolve("test.rdc"), "capture")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val imports = CaptureImports(this, temp.resolve("cache")) {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            metadata(it)
        }
        withTimeout(10.seconds) {
            val first = async { imports.inspect(path) }
            started.await()
            val others = List(100) { async(start = CoroutineStart.UNDISPATCHED) { imports.inspect(path) } }
            first.cancelAndJoin()
            release.complete(Unit)
            assertEquals(1, others.awaitAll().distinct().size)
            assertEquals(1, calls.get())

            val running = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val pending = CaptureImports(this, temp.resolve("other")) {
                try {
                    running.complete(Unit)
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            val last = async { pending.inspect(path) }
            running.await()
            last.cancelAndJoin()
            stopped.await()
        }
    }

    @Test
    fun rejectsChangesDuringReplay(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val path = Files.writeString(temp.resolve("test.rdc"), "before")
        supervisorScope {
            val cache = temp.resolve("cache")
            val imports = CaptureImports(this, cache) {
                metadata(it).also { Files.writeString(path, "after") }
            }
            val error = runCatching { imports.inspect(path) }.exceptionOrNull()
            assertEquals(Failure.CHANGED, (error as RenderDocException).reason)
            assertNull(CaptureStore(cache).lookup(captureRevision(path)))
        }
    }

    @Test
    fun evictionKeepsProjectAssociationsIndependent(@TempDir temp: Path) {
        val registry = CaptureRegistry()
        val file = temp.resolve("cache")
        val store = CaptureStore(file, capacity = 1)
        val captures = listOf("first", "second").map { name ->
            val path = Files.writeString(temp.resolve("$name.rdc"), name)
            val capture = ImportedCapture(captureRevision(path), metadata(path))
            store.save(capture, capture.revision.fingerprint())
            registry.associate(capture)
            capture
        }
        val reopened = CaptureStore(file)
        assertNull(reopened.lookup(captures.first().revision))
        assertEquals(captures.last().metadata, reopened.lookup(captures.last().revision))
        val project = CaptureRegistry()
        assertTrue(project.state.captures.isEmpty())
        val saved = XmlSerializer.serialize(registry.state)
        project.loadState(XmlSerializer.deserialize(saved, CaptureRegistry.State::class.java))
        assertEquals(captures.associate { it.revision.path to it.metadata.sha256 }, project.state.captures)
    }

    private fun metadata(path: Path) = CaptureMetadata(
        CaptureHeader("Vulkan", "local", ReplaySupport.SUPPORTED), captureRevision(path).sha256(),
        "Playground", null, null, null, false, null, null, 2, 0, setOf("Pixel"), true,
    )
}
