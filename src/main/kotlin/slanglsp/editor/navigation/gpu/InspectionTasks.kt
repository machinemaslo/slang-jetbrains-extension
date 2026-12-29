package slanglsp.editor.navigation.gpu

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.TexturePreviews

/** Inspection windows own their jobs; project disposal also cancels outstanding work. */
@Service(Service.Level.PROJECT)
internal class InspectionTasks(private val scope: CoroutineScope) {
    fun observe(block: suspend CoroutineScope.() -> Unit) = scope.launch(Dispatchers.EDT, block = block)
}

internal suspend fun CaptureChoice.detail(project: Project, query: ReplayQuery) =
    project.service<TexturePreviews>().inspect(site.path, fragment.digest, query)

/** One replaceable request per independent view. UI publication and cancellation run on the EDT. */
internal class InspectionRequest(private val project: Project, owner: Disposable) : Disposable {
    private var job: Job? = null

    init {
        Disposer.register(owner, this)
    }

    fun cancel() = job?.cancel()

    override fun dispose() {
        cancel()
    }

    fun <T> load(
        choice: CaptureChoice, failure: (String) -> Unit, fetch: suspend () -> T, display: (T) -> Unit,
    ) {
        cancel()
        job = project.service<InspectionTasks>().observe {
            fun current() = !project.isDisposed && ProjectTrust.isTrusted(project) && choice.current(project)
            if (!current()) return@observe failure(message("gpu.nav.stale"))
            try {
                val result = fetch()
                ensureActive()
                if (current()) display(result) else failure(message("gpu.nav.stale"))
            } catch (error: IOException) {
                ensureActive()
                failure(when ((error as? RenderDocException)?.reason) {
                    Failure.CHANGED -> message("gpu.nav.stale")
                    Failure.UNSUPPORTED -> message("vision.unsupported")
                    else -> message("vision.readFailed")
                })
            }
        }
    }
}

internal fun CaptureChoice.watch(project: Project, owner: Disposable, close: () -> Unit) {
    val watcher = project.service<InspectionTasks>().observe {
        project.service<RuntimeIndex>().snapshots.first { it.fragments[site.path] !== fragment || !ProjectTrust.isTrusted(project) }
        close()
    }
    Disposer.register(owner) { watcher.cancel() }
}
