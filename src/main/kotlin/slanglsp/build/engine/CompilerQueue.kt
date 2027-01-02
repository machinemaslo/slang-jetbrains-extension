package slanglsp.build.engine

import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import slanglsp.SlangBundle.message

internal enum class CompilerPriority { LIVE, USER, VALIDATION, BACKGROUND }

/** Callers retain cancellation ownership. Only queued, side-effect-free checks may share a result. */
internal class CompilerQueue<T : Any> {
    private class Ticket<T>(val key: Any?, var priority: CompilerPriority) {
        var waiting = 0
        var bypasses = 0
        var result: T? = null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val queue = mutableListOf<Ticket<T>>()
    private var busy = false
    private var waiting = 0
    private var retained = 0L

    fun run(
        priority: CompilerPriority,
        key: Any?,
        bytes: Long,
        check: () -> Unit,
        action: () -> T,
    ): T {
        ProgressManager.checkCanceled()
        val ticket = lock.withLock {
            val shared = if (key == null) null else queue.firstOrNull { it.key == key }
            if (waiting >= 64 || retained + bytes > 128L shl 20) throw IOException(message("build.engine.large"))
            val entry = shared ?: Ticket<T>(key, priority).also(queue::add)
            if (priority < entry.priority) entry.priority = priority
            entry.waiting++
            waiting++
            retained += bytes
            try {
                while (true) {
                    ProgressManager.checkCanceled()
                    check()
                    entry.result?.let { return it }
                    if (!busy && next() === entry) break
                    changed.await(10, TimeUnit.MILLISECONDS)
                }
                queue.remove(entry)
                queue.forEach { it.bypasses++ }
                busy = true
                entry
            } finally {
                waiting--
                retained -= bytes
                if (--entry.waiting == 0) queue.remove(entry)
            }
        }
        var result: T? = null
        try {
            return action().also { result = it }
        } finally {
            lock.withLock {
                busy = false
                ticket.result = result
                // Cancellation of the owner must not cancel independent callers.
                if (result == null && ticket.waiting > 0) queue.add(ticket)
                changed.signalAll()
            }
        }
    }

    private fun next(): Ticket<T>? =
        queue.firstOrNull { it.bypasses >= 8 } ?: queue.minByOrNull { it.priority }
}
