package slanglsp.gpu.capture

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureRevision
import slanglsp.renderdoc.token

/** Called on the session's IO dispatcher, only for accepted revisions from its private directory. */
internal class CaptureRetention(private val directory: Path, limit: Int) {
    private val capacity = limit.coerceIn(1, 100)
    private val accepted = ArrayDeque<CaptureRevision>()
    val latest get() = accepted.lastOrNull()

    fun record(revision: CaptureRevision, registry: CaptureRegistry) {
        require(Path.of(revision.path).parent == directory)
        accepted.removeAll { it.path == revision.path }
        accepted.addLast(revision)
        while (accepted.size > capacity) {
            val old = accepted.removeFirst()
            val path = Path.of(old.path)
            try {
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) continue
                old.checkCurrent()
                if (old.path !in registry.state.disabled || old.key == null) continue
                retire(old, path, registry)
            } catch (_: IOException) {
                // An external change or a locked file must never fail the accepted import.
            }
        }
    }

    private fun retire(old: CaptureRevision, path: Path, registry: CaptureRegistry) {
        val staging = Files.createTempDirectory(directory, ".retire-")
        val moved = staging.resolve(path.fileName)
        try {
            Files.move(path, moved, ATOMIC_MOVE)
            try {
                if (!Files.isRegularFile(moved, NOFOLLOW_LINKS)) return
                old.copy(path = moved.toString()).checkCurrent()
                registry.retireDisabled(old.path, old.token()) { Files.delete(moved) }
            } finally {
                // Never overwrite a new file at the original path. Keep the quarantined file on conflict.
                if (Files.exists(moved, NOFOLLOW_LINKS)) Files.move(moved, path)
            }
        } finally {
            Files.deleteIfExists(staging)
        }
    }
}
