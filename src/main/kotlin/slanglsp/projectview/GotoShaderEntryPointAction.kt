package slanglsp.projectview

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.language.SlangFileType
import slanglsp.language.filePresentation

class GotoShaderEntryPointAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val file = selectedFile(event)
        event.presentation.isEnabledAndVisible = file != null && filePresentation(file).entryPoints.isNotEmpty()
    }

    override fun actionPerformed(event: AnActionEvent) {
        val file = selectedFile(event) ?: return
        val documents = PsiDocumentManager.getInstance(file.project)
        val document = documents.getDocument(file) ?: return
        documents.performForCommittedDocument(document) {
            if (file.isValid) {
                navigate(file, document)
            }
        }
    }

    private fun navigate(file: PsiFile, document: Document) {
        val virtualFile = file.virtualFile ?: return
        val project = file.project
        val entries = filePresentation(file).entryPoints
        if (entries.isEmpty()) return

        if (entries.size == 1) {
            OpenFileDescriptor(project, virtualFile, entries.single().offset).navigate(true)
            return
        }

        val choices = entries.map { entry ->
            val label = SlangBundle.message(
                "project.view.shader.entry.point.choice",
                entry.name,
                entry.stages.joinToString(", "),
                document.getLineNumber(entry.offset) + 1,
            )
            EntryPointChoice(label, OpenFileDescriptor(project, virtualFile, entry.offset))
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
            .setTitle(SlangBundle.message("project.view.shader.entry.point.choose"))
            .setItemChosenCallback { choice ->
                if (choice.target.canNavigate()) {
                    choice.target.navigate(true)
                }
            }
            .createPopup()
            .showCenteredInCurrentWindow(project)
    }

    private fun selectedFile(event: AnActionEvent): PsiFile? {
        val file = event.getData(CommonDataKeys.PSI_ELEMENT) as? PsiFile ?: return null
        return file.takeIf { it.isValid && it.fileType === SlangFileType && it.virtualFile != null }
    }

    private class EntryPointChoice(private val label: String, val target: OpenFileDescriptor) {
        override fun toString(): String = label
    }
}
