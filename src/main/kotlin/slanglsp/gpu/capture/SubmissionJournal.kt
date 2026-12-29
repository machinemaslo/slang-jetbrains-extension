package slanglsp.gpu.capture

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.util.HexFormat

internal const val SUBMISSION_FILE = "shader-submitted"
private const val MAGIC = 0x534c414e47000001L
private const val HEADER = 32
private const val SLOTS = 64
private const val CAPACITY = 512
private const val ROW = 24 + CAPACITY * 32

/** Read only while a known revision is pending. A gap invalidates the batch, never the fallback. */
internal class SubmissionJournal(directory: Path, private val pid: Long) {
    private val path = directory.resolve("$SUBMISSION_FILE.$pid")
    private var cursor = 0L

    private fun FileChannel.block(offset: Long, size: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.hasRemaining()) {
            if (read(buffer, offset + buffer.position()) <= 0) throw IOException()
        }
        return buffer.flip()
    }

    fun drain(): List<Set<String>>? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return try {
            FileChannel.open(path, READ, NOFOLLOW_LINKS).use { file ->
                if (file.size() != HEADER + SLOTS * ROW.toLong()) return null
                val header = file.block(0, HEADER)
                if (header.long != MAGIC || header.long != pid) return null
                val latest = header.long
                if (latest < 0 || latest == Long.MAX_VALUE || header.long != 0L) return null
                if (latest < cursor || latest - cursor > SLOTS) {
                    cursor = latest
                    return null
                }
                val batches = mutableListOf<Set<String>>()
                for (sequence in cursor + 1..latest) {
                    val offset = HEADER + (sequence - 1) % SLOTS * ROW
                    val entry = file.block(offset, 24)
                    if (entry.long != sequence || entry.long == 0L) return null
                    val count = entry.long
                    if (count !in 1L..CAPACITY.toLong()) return null
                    val bytes = file.block(offset + 24, count.toInt() * 32).array()
                    if (file.block(offset, 8).long != sequence) return null
                    batches.add(buildSet {
                        for (i in bytes.indices step 32) add(HexFormat.of().formatHex(bytes, i, i + 32))
                    })
                }
                if (file.block(24, 8).long != 0L) return null
                cursor = latest
                batches
            }
        } catch (_: IOException) {
            null
        }
    }
}
