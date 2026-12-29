package slanglsp.editor.actions.renderdoc

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.forEachWithProgress
import com.intellij.platform.util.progress.withProgressText
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureRevision
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.shaderConfiguration
import slanglsp.settings.project.GpuConfigurable

@Service(Service.Level.PROJECT)
internal class CaptureImportTasks(private val project: Project, private val scope: CoroutineScope) {
    private val reported = linkedSetOf<CaptureRevision>()

    fun reportFailure(revision: CaptureRevision, failure: RenderDocException) {
        scope.launch(Dispatchers.EDT) {
            if (project.isDisposed || !ProjectTrust.isTrusted(project) || !reported.add(revision)) return@launch
            if (reported.size > 64) reported.remove(reported.first())
            val path = Path.of(revision.path)
            val content = StringUtil.escapeXmlEntities("${path.fileName}: ${reason(failure)}")
            NotificationGroupManager.getInstance().getNotificationGroup("Slang LSP")
                .createNotification(message("renderdoc.replay.failed"), content, NotificationType.WARNING)
                .addAction(NotificationAction.createExpiring(message("renderdoc.retry")) { _, _ ->
                    start(listOf(path), refresh = true)
                })
                .addAction(NotificationAction.create(message("gpu.title")) { _, _ ->
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, GpuConfigurable::class.java)
                })
                .notify(project)
        }
    }

    fun start(paths: List<Path>, refresh: Boolean = false) {
        if (paths.isEmpty()) return
        scope.launch {
            val files = paths.distinct()
            val failures = mutableListOf<String>()
            val registry = project.service<CaptureRegistry>()
            var summary = ""
            withBackgroundProgress(project, message("renderdoc.import.progress")) {
                files.forEachWithProgress { path ->
                    currentCoroutineContext().ensureActive()
                    if (!ProjectTrust.isTrusted(project)) return@forEachWithProgress
                    withProgressText(path.fileName.toString()) {
                        try {
                            val data = registry.importCapture(path, project.shaderConfiguration(), refresh).metadata
                            if (files.size == 1) {
                                summary = message(
                                    "renderdoc.import.single", path.fileName, data.header.api,
                                    data.drawCount, data.dispatchCount,
                                )
                            }
                        } catch (error: IOException) {
                            failures.add("${path.fileName}: ${reason(error)}")
                        }
                    }
                }
            }
            val result = summary.ifEmpty { message("renderdoc.import.count", files.size - failures.size, files.size) }
            val content = (listOf(result) + failures.take(3)).joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
            val type = if (failures.isEmpty()) NotificationType.INFORMATION else NotificationType.WARNING
            withContext(Dispatchers.EDT) {
                if (project.isDisposed || !ProjectTrust.isTrusted(project)) return@withContext
                NotificationGroupManager.getInstance().getNotificationGroup("Slang LSP")
                    .createNotification(message("renderdoc.import.title"), content, type)
                    .notify(project)
            }
        }
    }

    private fun reason(error: IOException): String = when ((error as? RenderDocException)?.reason) {
        Failure.UNAVAILABLE, Failure.BINDINGS -> message("renderdoc.import.unavailable")
        Failure.START -> message("renderdoc.validate.worker")
        Failure.ISOLATION -> message("renderdoc.isolation")
        Failure.EXIT -> message("renderdoc.replay.exit")
        Failure.UNSUPPORTED -> message("renderdoc.import.unsupported")
        Failure.CHANGED -> message("renderdoc.import.changed")
        Failure.TIMEOUT -> message("renderdoc.import.timeout")
        Failure.OPEN, null -> message("renderdoc.import.io")
        else -> message("renderdoc.import.replay")
    }
}
