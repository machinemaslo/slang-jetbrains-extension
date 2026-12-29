package slanglsp.gpu.capture

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.renderdoc.CaptureAnalysis
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureRevision
import slanglsp.renderdoc.CaptureStatus
import slanglsp.renderdoc.ImportedCapture
import slanglsp.renderdoc.captureRevision
import slanglsp.renderdoc.shaderConfiguration

private val binaryHash = Regex("[a-f0-9]{64}")

internal fun CaptureMetadata.containsShaders(expected: Set<String>): Boolean {
    if (degraded || expected.isEmpty()) return false
    val remaining = expected.toMutableSet()
    for (event in analysis.events) {
        for (key in event.shaders) analysis.shaders[key]?.binary?.let(remaining::remove)
        if (remaining.isEmpty()) return true
    }
    return false
}

private data class ExpectedFrame(
    val hashes: Set<String> = emptySet(),
    val inputs: Set<CaptureRevision> = emptySet(),
    val source: SourceProbe? = null,
) {
    fun current() = try {
        inputs.forEach(CaptureRevision::checkCurrent)
        source?.current?.invoke() != false
    } catch (_: IOException) {
        false
    }
}

private sealed interface Message {
    class Change(val reason: CaptureReason, val expected: ExpectedFrame) : Message
    class Source(val baseline: String, val probe: SourceProbe?) : Message
    class Frame(val request: Long, val revision: CaptureRevision) : Message
    class Completed(
        val request: Long, val candidate: Long, val revision: CaptureRevision,
        val capture: ImportedCapture?, val configuration: String,
    ) : Message
    class Timer(val event: CaptureEvent) : Message
    data object PolicyChanged : Message
    data object Drain : Message
}

/** One mailbox per application. Only the receive loop can publish or retire a capture. */
internal class CaptureSession(
    private val project: Project,
    private val directory: Path,
    limit: Int,
    pid: Long?,
) {
    private val registry = project.service<CaptureRegistry>()
    private val retention = CaptureRetention(directory, limit)
    private val journal = pid?.let { SubmissionJournal(directory, it) }
    private val inbox = Channel<Message>(Channel.BUFFERED)
    private val active = MutableStateFlow<String?>(null)
    @Volatile
    private var state = CaptureState()
    private val request get() = state.request

    fun observation(): Long? {
        val pending = state
        if (pending.exhausted || pending.stopped || pending.reason != null && pending.attempts == 0) return null
        return pending.request
    }

    suspend fun observePolicy() {
        registry.policyRevision.collect { inbox.send(Message.PolicyChanged) }
    }

    suspend fun finish() = inbox.send(Message.Drain)

    suspend fun frame(revision: CaptureRevision, observed: Long) {
        if (Path.of(revision.path).parent == directory) inbox.send(Message.Frame(observed, revision))
    }

    suspend fun manual() = inbox.send(Message.Change(CaptureReason.MANUAL, ExpectedFrame()))

    suspend fun signaled(): Boolean = withContext(Dispatchers.IO) {
        val path = directory.resolve("shader-reloaded")
        try {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@withContext false
            val revision = captureRevision(path)
            if (revision.path != path.toString() || revision.size !in 64L..65536L) return@withContext false
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(65537) }
            revision.checkCurrent()
            val hashes = bytes.decodeToString().trim().lines().toSet()
            if (bytes.size > 65536 || !hashes.all(binaryHash::matches)) return@withContext false
            inbox.send(Message.Change(CaptureReason.SIGNAL, ExpectedFrame(hashes, setOf(revision))))
            true
        } catch (_: IOException) {
            false
        }
    }

    suspend fun built(paths: Set<Path>) = withContext(Dispatchers.IO) {
        if (paths.size > 512) return@withContext
        var remaining = 128L * 1024 * 1024
        val hashes = try {
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.associate { path ->
                val revision = captureRevision(path)
                remaining -= revision.size
                if (remaining < 0 || revision.size !in 4L..64L * 1024 * 1024) return@withContext
                val hash = revision.sha256()
                revision.checkCurrent()
                revision to hash
            }
        } catch (_: IOException) {
            return@withContext
        }
        if (hashes.isNotEmpty()) inbox.send(Message.Change(CaptureReason.BUILD, ExpectedFrame(hashes.values.toSet(), hashes.keys)))
    }

    suspend fun observeSources() {
        val index = project.service<RuntimeIndex>()
        active.filterNotNull().collectLatest { path ->
            val snapshot = index.snapshots.first { path in it.fragments }
            val source = SourceReload(snapshot.fragments.getValue(path))
            source.observe({
                active.value == path && allowed(path) && path in registry.state.captures
            }) { inbox.send(Message.Source(path, it)) }
        }
    }

    private fun allowed(path: String): Boolean {
        val settings = registry.state
        return !project.isDisposed && ProjectTrust.isTrusted(project) && settings.automatic &&
            path !in settings.disabled && path !in settings.excluded
    }

    private suspend fun inspect(frame: Message.Frame, candidate: Long, expected: ExpectedFrame): Message.Completed {
        val revision = frame.revision
        var configuration = ""
        val capture = try {
            val path = Path.of(revision.path)
            val modified = Instant.parse(revision.modified)
            if (allowed(revision.path) && Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                expected.inputs.none { Instant.parse(it.modified) > modified } && expected.current()
            ) {
                configuration = project.shaderConfiguration()
                service<CaptureAnalysis>().inspect(path, expected = revision).takeIf {
                    (expected.hashes.isEmpty() || it.metadata.containsShaders(expected.hashes)) &&
                        expected.source?.matches(it.metadata) != false
                }
            } else null
        } catch (_: IOException) {
            null
        }
        return Message.Completed(frame.request, candidate, revision, capture, configuration)
    }

    suspend fun requests(
        onFailure: () -> Unit = {},
        frameTimeout: Duration? = 20.seconds,
        onMismatch: () -> Unit = {},
        trigger: suspend () -> Unit,
    ) = coroutineScope {
        var timer: Job? = null
        var expected = ExpectedFrame()
        var baseline = emptySet<String>()
        var lastSignal: Set<CaptureRevision>? = null
        var lastBuild: Set<CaptureRevision>? = null
        var number: Long? = null
        var sequence = 0L
        var inspecting: CaptureRevision? = null
        var importJob: Job? = null
        var draining = false
        var policy = registry.policyRevision.value
        val queue = ArrayDeque<Message.Frame>()
        fun transition(event: CaptureEvent): CaptureEffect {
            val result = state.reduce(event)
            state = result.state
            return result.effect
        }
        fun waitForSubmission(retry: Boolean) {
            timer?.cancel()
            val pending = state
            val binaries = expected.hashes
            val previous = baseline
            timer = launch(Dispatchers.IO) {
                if (retry) delay((250 * pending.attempts).milliseconds)
                else if (journal != null && pending.reason == CaptureReason.BUILD && binaries.isNotEmpty()) {
                    for (attempt in 0..10) {
                        val batches = journal.drain() ?: break
                        if (batches.any { batch -> batch.any { it in binaries && it !in previous } }) break
                        if (attempt < 10) delay(100.milliseconds)
                    }
                }
                inbox.send(Message.Timer(CaptureEvent.Submitted(pending.request)))
            }
        }
        fun resetWork() {
            timer?.cancel()
            importJob?.cancel()
            inspecting = null
            queue.clear()
            expected = ExpectedFrame()
        }
        fun change(reason: CaptureReason, target: ExpectedFrame) {
            val old = request
            val effect = transition(CaptureEvent.Change(reason))
            if (request == old) return
            resetWork()
            expected = target
            if (effect == CaptureEffect.WAIT) waitForSubmission(false)
        }
        fun advance(effect: CaptureEffect) {
            if (draining || queue.isNotEmpty()) return
            when (effect) {
                CaptureEffect.RETRY -> waitForSubmission(true)
                CaptureEffect.FAILED -> onFailure()
                else -> Unit
            }
        }
        for (message in inbox) {
            val revision = registry.policyRevision.value
            if (policy != revision) {
                policy = revision
                transition(CaptureEvent.Cancel)
                resetWork()
                lastSignal = null
                lastBuild = null
            }
            when (message) {
                Message.PolicyChanged -> Unit
                Message.Drain -> {
                    draining = true
                    timer?.cancel()
                }
                is Message.Change -> {
                    if (draining || !registry.state.automatic || !ProjectTrust.isTrusted(project) || !message.expected.current()) continue
                    val target = message.expected
                    when (message.reason) {
                        CaptureReason.SIGNAL -> {
                            if (target.inputs == lastSignal) continue
                            lastSignal = target.inputs
                            change(message.reason, target)
                        }
                        CaptureReason.BUILD -> {
                            if (target.inputs == lastBuild) continue
                            if (baseline.containsAll(target.hashes)) {
                                lastBuild = target.inputs
                                if (state.reason == CaptureReason.BUILD) {
                                    transition(CaptureEvent.Cancel)
                                    resetWork()
                                }
                            } else {
                                val old = request
                                change(message.reason, target.copy(source = expected.source?.takeUnless { state.exhausted }))
                                if (old != request) lastBuild = target.inputs
                            }
                        }
                        CaptureReason.MANUAL -> change(message.reason, ExpectedFrame())
                        CaptureReason.SOURCE -> error("Source changes require a baseline")
                    }
                }
                is Message.Source -> {
                    if (draining || message.baseline != active.value || !allowed(message.baseline)) continue
                    if (state.reason == CaptureReason.BUILD && !state.exhausted) change(CaptureReason.BUILD, expected.copy(source = message.probe))
                    else if (message.probe != null) change(CaptureReason.SOURCE, ExpectedFrame(source = message.probe))
                    else if (state.reason == CaptureReason.SOURCE) {
                        transition(CaptureEvent.Cancel)
                        resetWork()
                    }
                }
                is Message.Timer -> {
                    if (draining) continue
                    val effect = transition(message.event)
                    if (effect == CaptureEffect.TRIGGER) {
                        val pending = state
                        val authorization = policy
                        timer = launch(Dispatchers.IO) {
                            if (authorization != registry.policyRevision.value || !registry.state.automatic ||
                                !ProjectTrust.isTrusted(project)
                            ) return@launch
                            try {
                                trigger()
                            } catch (_: IOException) {
                                // A failed control connection can still have delivered the request.
                                if (frameTimeout == null) {
                                    inbox.send(Message.Timer(CaptureEvent.Timeout(pending.request, pending.attempts)))
                                    return@launch
                                }
                            }
                            if (frameTimeout != null) delay(frameTimeout)
                            else {
                                inbox.send(Message.Timer(CaptureEvent.Delivered(pending.request)))
                                return@launch
                            }
                            inbox.send(Message.Timer(CaptureEvent.Timeout(pending.request, pending.attempts)))
                        }
                    } else advance(effect)
                }
                is Message.Frame -> {
                    if (message.request != request || message.revision == retention.latest || message.revision == inspecting) continue
                    if (queue.none { it.revision == message.revision }) queue.addLast(message)
                }
                is Message.Completed -> {
                    if (message.request != request || message.candidate != state.importing) continue
                    inspecting = null
                    val capture = message.capture
                    val next = capture?.metadata?.frameNumber
                    val accepted = capture != null && allowed(message.revision.path) &&
                        (retention.latest == null || next != null && next > (number ?: Long.MAX_VALUE)) &&
                        expected.current() && try {
                            message.revision.checkCurrent()
                            true
                        } catch (_: IOException) {
                            false
                        }
                    currentCoroutineContext().ensureActive()
                    val effect = transition(CaptureEvent.Result(request, message.candidate,
                        accepted && policy == registry.policyRevision.value && allowed(message.revision.path)))
                    if (effect == CaptureEffect.ACCEPT) {
                        timer?.cancel()
                        val result = checkNotNull(capture)
                        registry.associate(result, message.configuration, retention.latest?.path)
                        retention.record(message.revision, registry)
                        number = next
                        active.value = message.revision.path
                        val analysis = result.metadata.analysis
                        baseline = buildSet {
                            for (event in analysis.events) {
                                for (key in event.shaders) analysis.shaders[key]?.binary?.let(::add)
                            }
                        }
                        expected = ExpectedFrame()
                        queue.clear()
                    } else {
                        if (allowed(message.revision.path)) {
                            registry.mark(message.revision.path, CaptureStatus.STALE)
                            onMismatch()
                        }
                        advance(effect)
                    }
                }
            }
            while (state.importing == null && queue.isNotEmpty()) {
                val frame = queue.removeFirst()
                val id = ++sequence
                if (transition(CaptureEvent.Frame(frame.request, id)) != CaptureEffect.IMPORT) continue
                timer?.cancel()
                val target = expected
                inspecting = frame.revision
                importJob = launch(Dispatchers.IO) { inbox.send(inspect(frame, id, target)) }
            }
            if (draining && state.importing == null) {
                transition(CaptureEvent.Stop)
                break
            }
        }
    }
}
