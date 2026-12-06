package slanglsp.editor.inspections.diagnostics

import com.intellij.openapi.components.Service
import java.nio.file.Path
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import slanglsp.analysis.SharedAnalysis
import slanglsp.analysis.WeightedCache
import slanglsp.editor.inspections.diagnostics.BatchDiagnostics.CompilationKey
import slanglsp.editor.inspections.diagnostics.BatchDiagnostics.ModuleOutput

/** Reuses verified compiler replies when the IDE restarts an external annotator pass. */
@Service(Service.Level.PROJECT)
internal class DiagnosticRetries(scope: CoroutineScope) {
    data class SourceKey(
        val path: Path,
        val digest: String,
        val includes: Hashed<List<Path>>,
        val macros: List<String>,
    )

    val results = DiagnosticResults(4L * 1024 * 1024, 128, 60.seconds, scope)
    private val inventories = WeightedCache<SourceKey, DiagnosticInputs>(4L * 1024 * 1024, 128)
    private val capturing = SharedAnalysis<SourceKey, DiagnosticInputs?>()
    private val watches = DiagnosticWatches()

    fun observations(key: SourceKey, text: String): DiagnosticInputs? = inventories[key] ?: capturing.compute(key) {
        inventories[key] ?: DiagnosticInputs.capture(
            mapOf(key.path to text), false, key.path.parent, key.includes.value, key.macros, mapOf(key.path to key.digest),
            watch = watches::share,
        )?.also { inputs ->
            val bytes = inputs.exclusiveBytes + 256L + 2L * key.path.toString().length + key.macros.sumOf { 48L + 2L * it.length }
            inventories.put(key, inputs, bytes, inputs.sharedMissWeights)
        }
    }

    fun invalidate(key: SourceKey, inputs: DiagnosticInputs) {
        inventories.getCurrent(key) { it !== inputs }
    }
}

/** Keeps completed outputs under a budget and shares any compiler invocation still in flight. */
internal class DiagnosticResults(
    byteBudget: Long,
    maxReplies: Int,
    private val retryWindow: Duration? = null,
    private val cleanupScope: CoroutineScope? = null,
) {
    private data class Reply(val output: ModuleOutput, val expires: ComparableTimeMark?)

    private val pending = SharedAnalysis<CompilationKey, ModuleOutput>(checkDeadlineOnCacheHit = true)
    private val replies = WeightedCache<CompilationKey, Reply>(byteBudget, maxReplies)
    private var nextExpiry: ComparableTimeMark? = null
    private var cleanupRunning = false

    fun check(key: CompilationKey, validate: () -> Unit, compile: () -> ModuleOutput): ModuleOutput =
        pending.compute(key, checkAfterJoin = validate) {
            val cached = synchronized(replies) {
                removeExpired()
                replies[key]?.output
            }
            validate()
            cached ?: compile().also { output ->
                validate()
                remember(key, output)
            }
        }

    private fun remember(key: CompilationKey, output: ModuleOutput) {
        if (retryWindow != null && retryWindow <= Duration.ZERO) return

        val bytes = key.exclusiveBytes +
            output.problems.sumOf { 128L + 2L * (it.file.length + it.message.length) } +
            output.activeSources.sumOf { 64L + 2L * it.toString().length }
        synchronized(replies) {
            removeExpired()
            val expires = retryWindow?.let { TimeSource.Monotonic.markNow() + it }
            replies.put(key, Reply(output, expires), bytes, key.disk.value.sharedMissWeights)
            if (expires != null && nextExpiry == null) {
                nextExpiry = expires
                scheduleCleanup()
            }
        }
    }

    // Called with the cache lock held. Hits before the earliest expiry just compare a timestamp.
    private fun removeExpired() {
        val first = nextExpiry ?: return
        val now = TimeSource.Monotonic.markNow()
        if (first > now) return

        var next: ComparableTimeMark? = null
        replies.removeEntriesMatching { _, reply ->
            val expires = checkNotNull(reply.expires)
            if (expires <= now) {
                true
            } else {
                if (next?.let { expires < it } != false) next = expires
                false
            }
        }
        nextExpiry = next
    }

    private fun scheduleCleanup() {
        val scope = cleanupScope ?: return
        if (cleanupRunning) return
        cleanupRunning = true
        scope.launch {
            while (true) {
                val wait = synchronized(replies) {
                    removeExpired()
                    val next = nextExpiry
                    if (next == null) {
                        cleanupRunning = false
                        return@launch
                    }
                    -next.elapsedNow()
                }
                delay(wait)
            }
        }
    }
}
