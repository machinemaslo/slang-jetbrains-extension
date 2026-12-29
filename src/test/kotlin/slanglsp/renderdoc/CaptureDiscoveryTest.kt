package slanglsp.renderdoc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.gpu.capture.SubmissionJournal
import slanglsp.gpu.capture.CaptureRetention

@Tag("gpu")
@Tag("platform")
@Tag("gpuFaultTest")
internal class CaptureDiscoveryTest {
    @Test
    fun retirementPreservesChangedAndReenabledCaptures(@TempDir temp: Path) {
        val root = temp.toRealPath()
        val registry = CaptureRegistry()
        val retention = CaptureRetention(root, 1)
        fun accept(name: String): Path {
            val file = Files.writeString(root.resolve(name), name)
            val revision = captureRevision(file)
            val metadata = CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), revision.sha256(), null, null, null, null,
                false, 1, null, 0, 0, emptySet(), false,
            )
            registry.associate(ImportedCapture(revision, metadata), supersedes = retention.latest?.path)
            return file
        }
        val first = accept("a.rdc")
        retention.record(captureRevision(first), registry)
        val second = accept("b.rdc")
        Files.writeString(first, "changed externally")
        retention.record(captureRevision(second), registry)
        assertEquals("changed externally", Files.readString(first))
        val third = accept("c.rdc")
        registry.enable(second.toString(), true)
        retention.record(captureRevision(third), registry)
        assertTrue(Files.exists(second))
        assertTrue(second.toString() in registry.state.captures)
        registry.enable(third.toString(), false)
        val revision = captureRevision(third)
        org.junit.jupiter.api.assertThrows<java.io.IOException> {
            registry.retireDisabled(revision.path, revision.token()) { throw java.io.IOException("locked") }
        }
        assertTrue(revision.path in registry.state.captures)
    }

    @Test
    fun journalPreservesReversionsAndRejectsIncompleteBatches(@TempDir temp: Path) {
        val reader = SubmissionJournal(temp, 42)
        val path = temp.resolve("shader-submitted.42")
        assertNull(reader.drain())
        val row = 24 + 512 * 32
        val data = ByteBuffer.allocate(32 + 64 * row).order(ByteOrder.LITTLE_ENDIAN)
        data.putLong(0x534c414e47000001L).putLong(42).putLong(3).putLong(0)
        fun write(sequence: Long, value: Byte) {
            data.position(32 + ((sequence - 1) % 64).toInt() * row)
            data.putLong(sequence).putLong(1).putLong(1).put(ByteArray(32) { value })
        }
        write(1, 1)
        write(2, 2)
        Files.write(path, data.array())
        assertNull(reader.drain())
        write(3, 1)
        Files.write(path, data.array())
        val a = setOf("01".repeat(32))
        assertEquals(listOf(a, setOf("02".repeat(32)), a), reader.drain())
        assertTrue(checkNotNull(reader.drain()).isEmpty())
        data.putLong(16, 68)
        Files.write(path, data.array())
        assertNull(reader.drain())
        write(69, 1)
        data.putLong(16, 69)
        Files.write(path, data.array())
        assertEquals(listOf(a), reader.drain())
        data.putLong(24, 1)
        Files.write(path, data.array())
        assertNull(reader.drain())
    }

    @Test
    fun onlyNewBinaryWritesRequestRecapture(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val output = Files.createDirectory(temp.resolve("shaders"))
        Files.writeString(output.resolve("existing.spv"), "unchanged")
        Files.writeString(temp.resolve("shader-reloaded"), "ready")
        val ready = Channel<Unit>(Channel.UNLIMITED)
        val batches = Channel<Set<Path>>(Channel.UNLIMITED)
        val watcher = launch {
            watchCaptures(setOf(temp), emptySet(), { ready.send(Unit) }, setOf(output), { batches.send(it) }) { _, _ ->
                error("unexpected capture")
            }
        }
        try {
            withTimeout(5.seconds) {
                ready.receive()
                Files.writeString(output.resolve("new.slang"), "source")
                val file = output.resolve("new.spv")
                repeat(10) { Files.writeString(file, "binary $it") }
                assertEquals(setOf(file), batches.receive())
            }
        } finally {
            watcher.cancelAndJoin()
        }
    }

    @Test
    fun reloadNotificationIsIndependentOfCaptureDiscovery(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val signals = Channel<Unit>(Channel.UNLIMITED)
        val watcher = launch {
            watchCaptures(setOf(temp), emptySet(), { signals.send(Unit) }) { _, _ ->
                error("Reload signal mistaken for a capture")
            }
        }
        try {
            withTimeout(5.seconds) {
                val signal = temp.resolve("shader-reloaded")
                Files.writeString(signal, "first")
                signals.receive()
                Files.writeString(signal, "second")
                signals.receive()
            }
        } finally {
            watcher.cancelAndJoin()
        }
    }

    @Test
    fun coalescesWritesAndTracksRenamesAndDeletion(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val events = Channel<Pair<Path, CaptureRevision?>>(Channel.UNLIMITED)
        val first = Files.writeString(temp.resolve("first.rdc"), "a")
        val watcher = launch { watchCaptures(setOf(temp), emptySet()) { path, rev -> events.send(path to rev) } }
        try {
            withTimeout(15.seconds) {
                assertEquals(first, events.receive().first)
                Files.writeString(temp.resolve("partial.rdc.tmp"), "ignored")
                val second = Files.move(first, temp.resolve("second.RDC"))
                repeat(100) { Files.writeString(second, "version $it") }
                val batch = List(2) { events.receive() }.toMap()
                assertTrue(first in batch && batch[first] == null)
                assertEquals(captureRevision(second), batch[second])
                Files.delete(second)
                assertEquals(second to null, events.receive())
            }
        } finally {
            watcher.cancelAndJoin()
        }
    }
}
