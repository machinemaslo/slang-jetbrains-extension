package slanglsp.renderdoc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.gpu.capture.SubmissionJournal

@EnabledOnOs(OS.LINUX)
@Tag("gpu")
@Tag("platform")
internal class SubmissionJournalTest {
    @Test
    fun detectsOverrunsAndRejectsInvalidBatchesWithoutPublishingPartialResults(@TempDir directory: Path) {
        val path = directory.resolve("shader-submitted.42")
        val rowSize = 24 + 512 * 32
        val bytes = ByteBuffer.allocate(32 + 64 * rowSize).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putLong(0x534c414e47000001L).putLong(42)
        val journal = SubmissionJournal(directory, 42)
        fun publish(sequence: Long, stamp: Long = sequence, count: Long = 1) {
            bytes.putLong(16, sequence)
            bytes.position(32 + ((sequence - 1) % 64).toInt() * rowSize)
            bytes.putLong(stamp).putLong(1).putLong(count).put(ByteArray(32) { sequence.toByte() })
        }
        fun drain(): List<Set<String>>? {
            Files.write(path, bytes.array())
            return journal.drain()
        }
        for (sequence in 1L..64L) publish(sequence)
        assertEquals(64, drain()?.size)
        assertEquals(emptyList<Set<String>>(), drain())
        publish(65)
        publish(66, stamp = 2)
        assertNull(drain())
        publish(66, count = 513)
        assertNull(drain())
        publish(66)
        assertEquals(listOf(setOf("41".repeat(32)), setOf("42".repeat(32))), drain())
        publish(131)
        assertNull(drain())
        publish(132)
        bytes.putLong(24, 1)
        assertNull(drain())
        bytes.putLong(24, 0)
        assertEquals(listOf(setOf("84".repeat(32))), drain())
    }
}
