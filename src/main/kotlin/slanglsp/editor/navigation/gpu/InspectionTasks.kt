package slanglsp.editor.navigation.gpu

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.runtime.RuntimeIndex

/** Inspection windows own their jobs; project disposal also cancels outstanding work. */
@Service(Service.Level.PROJECT)
internal class InspectionTasks(private val scope: CoroutineScope) {
    fun observe(block: suspend CoroutineScope.() -> Unit) = scope.launch(Dispatchers.EDT, block = block)
}

internal fun CaptureChoice.watch(project: Project, owner: Disposable, close: () -> Unit) {
    val watcher = project.service<InspectionTasks>().observe {
        project.service<RuntimeIndex>().snapshots.first { it.fragments[site.path] !== fragment || !ProjectTrust.isTrusted(project) }
        close()
    }
    Disposer.register(owner) { watcher.cancel() }
}
