package slanglsp.editor.actions.renderdoc

import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.FileDropEvent
import com.intellij.openapi.editor.FileDropHandler
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.SlangBundle
import slanglsp.analysis.ProjectTrust

internal class ImportCaptureAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        event.presentation.isEnabledAndVisible = project != null && ProjectTrust.isTrusted(project) &&
            (event.place != ActionPlaces.PROJECT_VIEW_POPUP || selection(event).isNotEmpty())
        if (event.place == ActionPlaces.PROJECT_VIEW_POPUP) {
            event.presentation.text = SlangBundle.message("renderdoc.import.title")
        }
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        if (!ProjectTrust.isTrusted(project)) return
        if (event.place == ActionPlaces.PROJECT_VIEW_POPUP) {
            project.service<CaptureImportTasks>().start(selection(event).map { it.toNioPath() })
            return
        }
        chooseCaptures(project)
    }

    private fun selection(event: AnActionEvent): List<VirtualFile> =
        event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList()?.takeIf { it.all(::isCapture) }.orEmpty()
}

private fun isCapture(file: VirtualFile) =
    file.isInLocalFileSystem && !file.isDirectory && file.extension.equals("rdc", ignoreCase = true)

internal fun chooseCaptures(project: Project) {
    if (!ProjectTrust.isTrusted(project)) return
    val descriptor = FileChooserDescriptorFactory.multiFiles()
        .withExtensionFilter("rdc")
        .withTitle(SlangBundle.message("renderdoc.import.title"))
    FileChooser.chooseFiles(descriptor, project, null) { files ->
        if (!project.isDisposed) {
            project.service<CaptureImportTasks>().start(files.filter(::isCapture).map { it.toNioPath() })
        }
    }
}

internal class CaptureDropHandler : FileDropHandler {
    override suspend fun handleDrop(e: FileDropEvent): Boolean {
        if (e.files.isEmpty() || e.files.any { !it.extension.equals("rdc", ignoreCase = true) }) return false
        if (!ProjectTrust.isTrusted(e.project)) return false
        e.project.service<CaptureImportTasks>().start(e.files.map { it.toPath() })
        return true
    }
}
