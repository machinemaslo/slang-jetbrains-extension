package slanglsp.editor.inspections.synchronization

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle.message

internal class DivergentGroupSyncInspection : LocalInspectionTool() {
    override fun getShortName() = "SlangDivergentGroupSync"

    override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor>? {
        if (file.textLength > MAX_SOURCE_LENGTH) return null
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        for ((offset, semantic) in divergentBarriers(file.viewProvider.contents)) {
            val call = file.findElementAt(offset) ?: continue
            holder.registerProblem(call, message("sync.divergent.problem", semantic))
        }
        return holder.resultsArray
    }
}
