package slanglsp.editor.inspections.contracts

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle.message
import slanglsp.gpu.validation.currentBuffers

internal class LayoutContractInspection : LocalInspectionTool() {
    override fun getShortName() = "SlangLayoutContract"

    override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor> {
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        val shader = file.virtualFile ?: return holder.resultsArray
        val project = file.project
        val headers = ContractHeaders(project, shader)
        val buffers by lazy { file.currentBuffers() }
        val issues = layoutMismatches(file.viewProvider.contents, { name, offset ->
            buffers?.resource(name, offset)
        }, headers::assertions)
        if (isOnTheFly) {
            val watches = if (headers.dependencies.isEmpty()) project.getServiceIfCreated(ContractWatches::class.java)
            else project.service<ContractWatches>()
            watches?.track(shader, headers.dependencies)
        }
        for ((declaration, offset, host, buffer, layout, member, expected, actual, relative) in issues) {
            val element = file.findElementAt(declaration.start) ?: continue
            if (element.textRange.startOffset != declaration.start || element.text != declaration.text) continue
            val description = if (member == null) {
                message("layout.contract.stride", host, expected.toString(), buffer, layout, actual.toString())
            } else {
                message("layout.contract.offset", host, member, expected.toString(), buffer, layout, actual.toString())
            }
            val header = relative?.let(headers::snapshot)
            val evidence = if (header == null) description else message(
                "layout.contract.assertion", description, relative, (header.document.getLineNumber(offset) + 1).toString(),
            )
            holder.registerProblem(
                element, evidence, ProblemHighlightType.GENERIC_ERROR_OR_WARNING,
                ShowContract(offset, file.modificationStamp, relative, header?.stamp),
            )
        }
        return holder.resultsArray
    }
}

private class ShowContract(
    private val offset: Int,
    private val stamp: Long,
    private val relative: String?,
    private val headerStamp: Long?,
) : LocalQuickFix {
    override fun getFamilyName() = if (relative == null) message("layout.contract.navigate")
    else message("layout.contract.navigate.assertion")
    override fun startInWriteAction() = false
    override fun availableInBatchMode() = false

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val file = descriptor.psiElement?.containingFile ?: return
        if (file.modificationStamp != stamp) return
        val shader = file.virtualFile ?: return
        val target = if (relative == null) shader else {
            val header = ContractHeaders(project, shader).snapshot(relative) ?: return
            if (header.stamp != headerStamp) return
            header.file
        }
        OpenFileDescriptor(project, target, offset).navigate(true)
    }
}
