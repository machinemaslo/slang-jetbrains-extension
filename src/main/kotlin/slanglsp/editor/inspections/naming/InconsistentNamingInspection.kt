package slanglsp.editor.inspections.naming

import com.intellij.codeInspection.GlobalInspectionContext
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ex.ExternalAnnotatorBatchInspection
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.psi.PsiFile
import slanglsp.editor.inspections.BatchInspectionResults

class InconsistentNamingInspection : LocalInspectionTool(), ExternalAnnotatorBatchInspection {
    override fun getShortName(): String {
        return ID
    }

    override fun checkFile(
        file: PsiFile,
        context: GlobalInspectionContext,
        manager: InspectionManager,
    ): Array<ProblemDescriptor> {
        val descriptors = super<ExternalAnnotatorBatchInspection>.checkFile(file, context, manager)
        runReadActionBlocking { BatchInspectionResults.track(context, file, ID, descriptors) }
        return descriptors
    }

    companion object {
        const val ID: String = "SlangInconsistentNaming"
    }
}
