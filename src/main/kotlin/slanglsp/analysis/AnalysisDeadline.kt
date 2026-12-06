package slanglsp.analysis

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ex.ApplicationEx
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/** One shared budget for an annotator and all of its nested reference/definition requests. */
internal class AnalysisDeadline private constructor(budget: Duration) : AutoCloseable {
    private val previous = DEADLINE.get()

    init {
        val requested = TimeSource.Monotonic.markNow() + budget
        DEADLINE.set(previous?.let { minOf(it, requested) } ?: requested)
    }

    override fun close() {
        if (previous == null) {
            DEADLINE.remove()
        } else {
            DEADLINE.set(previous)
        }
    }

    companion object {
        private val DEADLINE = ThreadLocal<ComparableTimeMark?>()

        @JvmStatic
        fun open(): AnalysisDeadline {
            return open(10.seconds)
        }

        @JvmStatic
        fun open(budget: Duration): AnalysisDeadline {
            return AnalysisDeadline(budget)
        }

        @JvmStatic
        fun open(budget: java.time.Duration): AnalysisDeadline {
            return open(budget.toKotlinDuration())
        }

        fun remainingMillis(): Int = remaining().inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

        private fun remaining(): Duration {
            val remaining = -checkNotNull(DEADLINE.get()).elapsedNow()
            if (remaining <= Duration.ZERO) {
                throw CompletionException(TimeoutException("Slang analysis timed out"))
            }
            return remaining
        }

        /** Release an owned request when cancellation or a deadline ends the wait early. */
        fun <T> awaitOwned(request: CompletableFuture<T?>): T? {
            return try {
                await(request)
            } finally {
                if (!request.isDone) {
                    request.cancel(true)
                }
            }
        }

        fun <T> await(future: CompletableFuture<T?>?): T? {
            if (DEADLINE.get() == null) {
                return open().use { await(future) }
            }

            val nanos = remaining().inWholeNanoseconds
            // Only pending work needs a deadline. Use a private future so it cannot cancel other consumers.
            val bounded = if (future!!.isDone) future else future.copy().orTimeout(nanos, TimeUnit.NANOSECONDS)
            try {
                return awaitWithWritePriority(bounded)
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                var cause: Throwable = failure
                while (true) {
                    val next = cause.cause ?: break
                    if (next === cause) {
                        break
                    }
                    cause = next
                }

                if (cause is TimeoutException) {
                    throw CompletionException(cause)
                }
                throw failure
            } finally {
                if (!bounded.isDone) {
                    bounded.cancel(false)
                }
            }
        }

        private fun <T> awaitWithWritePriority(future: CompletableFuture<T>): T {
            val app = ApplicationManager.getApplication() as? ApplicationEx
            if (future.isDone || app == null || !app.holdsReadLock() || app.isWriteAccessAllowed) {
                return ProgressIndicatorUtils.awaitWithCheckCanceled(future)
            }

            // Some IDE callers hold a read lock across annotation or navigation. A pending
            // write can block the request's background read action until this caller yields.
            val indicator = ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator()
            @Suppress("JavaDefaultMethodsNotOverriddenByDelegation") // The wait only calls checkCanceled.
            val writeSensitive = object : ProgressIndicator by indicator {
                override fun checkCanceled() {
                    if (app.isWriteActionPending) {
                        throw ProcessCanceledException()
                    }
                    ProgressManager.checkCanceled()
                }
            }
            return ProgressIndicatorUtils.awaitWithCheckCanceled(future, writeSensitive)
        }
    }
}
