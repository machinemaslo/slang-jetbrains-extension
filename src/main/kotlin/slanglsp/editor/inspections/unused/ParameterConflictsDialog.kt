package slanglsp.editor.inspections.unused

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.refactoring.ui.ConflictsDialog
import com.intellij.util.containers.MultiMap
import slanglsp.SlangBundle

internal class ParameterConflictsDialog(
    project: Project,
    conflicts: MultiMap<PsiElement, String>,
    private val applyRefactoring: () -> Unit,
) : ConflictsDialog(project, conflicts, null, true, false) {
    init {
        val command = SlangBundle.message("unused.parameter.change.signature")
        title = command
        setCommandName(command)
        setOKButtonText(SlangBundle.message("unused.parameter.conflicts.next"))
    }

    public override fun doOKAction() {
        if (!isOKActionEnabled) {
            return
        }
        super.doOKAction()
        applyRefactoring()
    }
}
