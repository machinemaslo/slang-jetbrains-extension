package slanglsp.analysis

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** Shares successful work without making a caller inherit another caller's cancellation or failure. */
internal class SharedAnalysis<K : Any, V>(
    private val keepCompleted: Boolean = false,
    singleRevision: Boolean = false,
    private val checkDeadlineOnCacheHit: Boolean = false,
) {
    private val requests = if (singleRevision) null else ConcurrentHashMap<K, CompletableFuture<V?>>()
    private var latest: Pair<K, CompletableFuture<V?>>? = null

    fun compute(
        key: K,
        checkBeforeJoin: () -> Unit = ProgressManager::checkCanceled,
        checkAfterJoin: () -> Unit = {},
        shareable: (V) -> Boolean = { true },
        accept: (V) -> Boolean = { true },
        calculate: () -> V,
    ): V {
        while (true) {
            var producer = false
            fun start(): CompletableFuture<V?> {
                producer = true
                return CompletableFuture()
            }

            val pending = if (requests != null) {
                checkBeforeJoin()
                requests.computeIfAbsent(key) { start() }
            } else synchronized(this) {
                checkBeforeJoin()
                latest?.takeIf { it.first == key }?.second ?: start().also { latest = key to it }
            }

            if (producer) {
                var shared: V? = null
                try {
                    val result = calculate()
                    if (result != null && shareable(result)) {
                        shared = result
                    }
                    return result
                } finally {
                    if (!keepCompleted || shared == null) {
                        forget(key, pending)
                    }
                    pending.complete(shared)
                }
            }

            val completed = pending.isDone
            if (!completed) {
                val application = ApplicationManager.getApplication()
                // A producer can need a read action. Waiting with a read lock can block that action.
                if (application.isReadAccessAllowed || application.isDispatchThread) {
                    return calculate()
                }
            }
            val result = if (completed && !checkDeadlineOnCacheHit) {
                pending.getNow(null)
            } else {
                AnalysisDeadline.await(pending)
            }
            checkAfterJoin()
            if (result != null) {
                if (accept(result)) return result

                forget(key, pending)
            }
            // A failed producer leaves waiters free to retry with their own deadline.
        }
    }

    private fun forget(key: K, pending: CompletableFuture<V?>) {
        if (requests != null) {
            requests.remove(key, pending)
        } else {
            synchronized(this) {
                if (latest?.second === pending) {
                    latest = null
                }
            }
        }
    }
}
