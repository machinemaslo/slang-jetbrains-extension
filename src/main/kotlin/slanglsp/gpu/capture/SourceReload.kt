package slanglsp.gpu.capture

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.messages.MessageBusConnection
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import slanglsp.analysis.captureText
import slanglsp.analysis.sourceDigest
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.entryName
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.ShaderModule

/** A save can request a probe. Only debug records from executed shaders can confirm the reload. */
internal class SourceReload(private val fragment: RuntimeFragment) {
    private val generation = AtomicLong()
    private val recorded = hashMapOf<String, String>()
    private val owners = buildMap<String, MutableSet<String>> {
        val used = fragment.frame.events.flatMapTo(hashSetOf()) { it.shaders }
        for (id in used) {
            val match = fragment.versions.verifiedMatch(id) ?: continue
            val shader = fragment.frame.shaders.getValue(id)
            if (shader.sources.isEmpty() || shader.sources.size != match.revisions.size) continue
            val paths = match.recordedPaths
            if (paths.keys != match.revisions.keys) continue
            if (paths.any { (path, original) -> path in recorded && recorded[path] != original }) continue
            recorded.putAll(paths)
            for (path in match.revisions.keys) getOrPut(path) { hashSetOf() }.add(id)
        }
    }

    private fun subscribe(saves: Channel<Unit>): MessageBusConnection {
        val connection = ApplicationManager.getApplication().messageBus.connect()
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                var changed = false
                for (event in events) {
                    val path = event.path
                    if (path !in owners) continue
                    synchronized(pending) { pending.add(path) }
                    changed = true
                }
                if (changed) {
                    generation.incrementAndGet()
                    saves.trySend(Unit)
                }
            }
        })
        return connection
    }

    private val pending = hashSetOf<String>()

    suspend fun observe(allowed: () -> Boolean, request: suspend (SourceProbe?) -> Unit) {
        if (owners.isEmpty()) return
        val saves = Channel<Unit>(Channel.CONFLATED)
        val connection = subscribe(saves)
        try {
            saves.receiveAsFlow().collectLatest {
                if (!allowed()) return@collectLatest
                schedule(allowed, request)
            }
        } finally {
            connection.disconnect()
            saves.close()
        }
    }

    private suspend fun schedule(allowed: () -> Boolean, request: suspend (SourceProbe?) -> Unit) {
        delay(1500.milliseconds)
        if (!allowed()) return
        val revision = generation.get()
        val paths = synchronized(pending) { pending.toSet() }
        val changes = linkedMapOf<String, String>()
        var remaining = 64L * 1024 * 1024
        try {
            for (path in paths) {
                currentCoroutineContext().ensureActive()
                val file = fragment.previewFiles[path] ?: return
                remaining -= file.length
                if (remaining < 0) return
                val digest = file.savedDigest(path) ?: return
                if (digest != fragment.versions.matches.getValue(owners.getValue(path).first()).revisions[path]) {
                    changes[path] = digest
                }
            }
        } catch (_: IOException) {
            return
        }
        currentCoroutineContext().ensureActive()
        if (generation.get() != revision) return
        if (changes.isEmpty()) {
            request(null)
            return
        }
        val ids = changes.keys.flatMapTo(hashSetOf()) { owners.getValue(it) }
        val shaders = ids.map(fragment.frame.shaders::getValue)
        val expected = changes.mapKeys { recorded.getValue(it.key) }
        if (expected.size != changes.size) return
        request(SourceProbe(shaders, expected) {
            generation.get() == revision && changes.all { (path, digest) ->
                fragment.previewFiles[path]?.savedDigest(path) == digest
            } && generation.get() == revision
        })
    }
}

private fun VirtualFile.savedDigest(expectedPath: String): String? {
    if (!isValid || path != expectedPath || length > 16L * 1024 * 1024) return null
    val stamp = modificationStamp
    val digest = sourceDigest(captureText(contentsToByteArray().toString(charset)))
    return digest.takeIf { isValid && path == expectedPath && stamp == modificationStamp }
}

internal class SourceProbe(
    private val originals: List<ShaderModule>,
    private val changes: Map<String, String>,
    val current: () -> Boolean,
) {
    fun matches(capture: CaptureMetadata): Boolean {
        if (capture.degraded || originals.isEmpty() || changes.isEmpty()) return false
        val ids = capture.analysis.events.flatMapTo(hashSetOf()) { it.shaders }
        val expected = originals.associateBy { it.identity(changes) }
        if (expected.size != originals.size) return false
        val found = hashSetOf<Identity>()
        for (id in ids) {
            val shader = capture.analysis.shaders[id] ?: continue
            val identity = shader.identity(emptyMap())
            val prior = expected[identity] ?: continue
            if (!found.add(identity) || shader.binary.isBlank() || shader.binary == prior.binary) return false
        }
        return found.size == expected.size
    }

    private data class Identity(
        val stage: String, val entry: String, val compiler: String, val options: List<String>,
        val sources: Map<String, String>, val count: Int,
    )

    private fun ShaderModule.identity(edits: Map<String, String>) = Identity(
        stage, entryName, compiler, options, sources.associate {
            val path = it.path.replace('\\', '/')
            path to (edits[path] ?: it.digest)
        }, sources.size,
    )
}
