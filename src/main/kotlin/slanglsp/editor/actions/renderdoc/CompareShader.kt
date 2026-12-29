package slanglsp.editor.actions.renderdoc

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.editor.navigation.gpu.InspectionTasks
import slanglsp.gpu.runtime.CompilationDatabase
import slanglsp.gpu.runtime.RuntimeIndex

internal class CompareShader : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.let(ProjectTrust::isTrusted) == true &&
            event.getData(CommonDataKeys.VIRTUAL_FILE)?.extension.equals("slang", true)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val index = project.service<RuntimeIndex>()
        val snapshot = index.snapshot
        val stamp = file.modificationStamp
        project.service<InspectionTasks>().observe {
            val result = withContext(Dispatchers.IO) {
                try {
                    project.service<CompilationDatabase>().compare(file, snapshot)
                } catch (_: IOException) {
                    null
                }
            }
            ensureActive()
            if (!ProjectTrust.isTrusted(project)) return@observe
            val matched = result != null && index.snapshot === snapshot && file.isValid && file.modificationStamp == stamp
            val text = if (matched) message("gpu.compare.match") else message("gpu.compare.unknown")
            Messages.showInfoMessage(project, text, message("action.Slang.CompareShader.text"))
        }
    }
}
