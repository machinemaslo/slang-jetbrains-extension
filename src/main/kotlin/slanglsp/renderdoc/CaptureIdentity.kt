package slanglsp.renderdoc

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

internal data class CaptureRevision(val path: String, val key: String?, val size: Long, val modified: String) {
    fun checkCurrent() {
        if (captureRevision(Path.of(path)) != this) throw RenderDocException(Failure.CHANGED, path)
    }

    /** Samples only select candidates. Reuse across paths always requires an exact digest. */
    fun fingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteBuffer.allocate(4096)
        FileChannel.open(Path.of(path)).use { channel ->
            for (position in setOf(0L, (size - block.capacity()).coerceAtLeast(0))) {
                channel.position(position)
                block.clear()
                while (block.hasRemaining() && channel.read(block) > 0) {
                    // A file channel may return a short read.
                }
                digest.update(block.flip())
            }
        }
        return "$size:${digest.hex()}"
    }

    fun sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteBuffer.allocate(256 * 1024)
        FileChannel.open(Path.of(path)).use { channel ->
            while (channel.read(block) >= 0) {
                digest.update(block.flip())
                block.clear()
            }
        }
        return digest.hex()
    }
}

internal fun captureRevision(path: Path): CaptureRevision {
    val file = path.toRealPath()
    val attributes = Files.readAttributes(file, BasicFileAttributes::class.java)
    if (!attributes.isRegularFile) throw RenderDocException(Failure.OPEN, file.toString())
    return CaptureRevision(
        file.toString(), attributes.fileKey()?.toString(), attributes.size(), attributes.lastModifiedTime().toString(),
    )
}

private fun MessageDigest.hex(): String = HexFormat.of().formatHex(digest())
