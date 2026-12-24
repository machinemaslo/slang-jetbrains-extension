package slanglsp.editor.actions.renderdoc

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectTrust
import slanglsp.renderdoc.CaptureLocations
import slanglsp.renderdoc.CaptureRegistry

internal class CaptureManagement : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.let(ProjectTrust::isTrusted) == true
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        if (!ProjectTrust.isTrusted(project)) return
        val registry = project.service<CaptureRegistry>()
        val action = event.actionManager.getId(this)
        val title = event.presentation.text
        if (action == "Slang.TrustCaptures") {
            FileChooser.chooseFiles(FileChooserDescriptorFactory.singleDir().withTitle(title), project, null) { files ->
                files.singleOrNull()?.let { project.service<DirectoryTrust>().add(it.toNioPath()) }
            }
            return
        }
        val items = when (action) {
            "Slang.UntrustCaptures" -> service<CaptureLocations>().trusted(project).map { it.toString() }
            "Slang.DiscoveredCaptures" -> registry.status.keys.filterNot { it in registry.state.captures }
            else -> registry.state.captures.keys.toList()
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(items.sorted())
            .setTitle(title)
            .setItemChosenCallback { path ->
                when (action) {
                    "Slang.RemoveCapture" -> registry.remove(path)
                    "Slang.UntrustCaptures" -> service<CaptureLocations>().set(project, Path.of(path), false)
                    else -> project.service<CaptureImportTasks>().start(
                        listOf(Path.of(path)), refresh = action == "Slang.ReanalyzeCapture",
                    )
                }
            }.createPopup().showCenteredInCurrentWindow(project)
    }
}

@Service(Service.Level.PROJECT)
internal class DirectoryTrust(private val project: Project, private val scope: CoroutineScope) {
    fun add(path: Path) {
        scope.launch(Dispatchers.IO) {
            try {
                service<CaptureLocations>().set(project, path.toRealPath(), true)
            } catch (_: IOException) {
                withContext(Dispatchers.EDT) {
                    com.intellij.openapi.ui.Messages.showErrorDialog(
                        project, slanglsp.SlangBundle.message("renderdoc.directory.error"),
                        slanglsp.SlangBundle.message("renderdoc.import.title"),
                    )
                }
            }
        }
    }
}
