package slanglsp.analysis

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NlsContexts.ProgressTitle
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Runs blocking editor analysis with cancellable progress and delivers the result on the EDT. */
@Service(Service.Level.PROJECT)
internal class EditorAnalysisTasks(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    private val serialQueue = Mutex()

    fun <T> launch(
        @ProgressTitle
        title: String,
        onFailure: ((Exception) -> Unit)? = null,
        serial: Boolean = false,
        compute: () -> T,
        onSuccess: (T) -> Unit,
    ): Job {
        val operation: suspend () -> Unit = {
            analyzeAndApply(onFailure, {
                withBackgroundProgress(project, title) {
                    // Analysis can block on LSP futures. Keep it off the EDT and interrupt it on cancellation.
                    runInterruptible(Dispatchers.IO, compute)
                }
            }, onSuccess)
        }
        if (!serial) {
            return scope.launch { operation() }
        }

        return launchSerial(operation)
    }

    fun launchBatch(@ProgressTitle title: String, execute: suspend () -> Unit): Job = launchSerial {
        withBackgroundProgress(project, title) {
            execute()
        }
    }

    suspend fun <T> runStep(compute: () -> T, onFailure: ((Exception) -> Unit)? = null, onSuccess: (T) -> Unit) {
        analyzeAndApply(onFailure, { runInterruptible(Dispatchers.IO, compute) }, onSuccess)
    }

    // Enter the queue in submission order and hold the lock through the EDT callbacks.
    private fun launchSerial(execute: suspend () -> Unit): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        serialQueue.withLock {
            execute()
        }
    }

    private suspend fun <T> analyzeAndApply(
        onFailure: ((Exception) -> Unit)?,
        compute: suspend () -> T,
        onSuccess: (T) -> Unit,
    ) {
        val result =
            try {
                compute()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val report = onFailure ?: throw failure

                onEdt {
                    report(failure)
                }
                return
            }

        onEdt {
            onSuccess(result)
        }
    }

    private suspend fun onEdt(action: () -> Unit) {
        withContext(Dispatchers.EDT) {
            if (!project.isDisposed) {
                action()
            }
        }
    }
}
