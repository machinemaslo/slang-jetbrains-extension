package slanglsp.renderdoc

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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Tag("gpu")
@Tag("platform")
internal class CaptureDiscoveryTest {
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
