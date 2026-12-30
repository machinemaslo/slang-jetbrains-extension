package slanglsp.editor.inspections.expressions

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.SlangBundle.message

internal enum class ExpressionIssue(val id: String) {
    DIVISION("SlangIntegerDivision"),
    NORMALIZE("SlangZeroNormalization"),
    SATURATE("SlangSaturateComparison"),
    OVERWRITE("SlangOverwrittenLocal"),
}

// All four tools use the same provider and file dependency, including in batch mode.
private fun findingsFor(file: PsiFile) = CachedValuesManager.getCachedValue(file) {
    CachedValueProvider.Result.create(expressionFindings(file.text), file)
}

internal abstract class ExpressionInspection(private val issue: ExpressionIssue) : LocalInspectionTool() {
    override fun getShortName() = issue.id

    override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor>? {
        if (file.textLength > MAX_SOURCE_LENGTH) return null
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        for ((kind, offset) in findingsFor(file)) {
            if (kind != issue) continue
            val element = file.findElementAt(offset) ?: continue
            val description = when (issue) {
                ExpressionIssue.DIVISION -> message("expression.division.problem")
                ExpressionIssue.NORMALIZE -> message("expression.normalize.problem")
                ExpressionIssue.SATURATE -> message("expression.saturate.problem")
                ExpressionIssue.OVERWRITE -> message("expression.overwrite.problem", element.text)
            }
            holder.registerProblem(element, description)
        }
        return holder.resultsArray
    }
}

internal class IntegerDivisionInspection : ExpressionInspection(ExpressionIssue.DIVISION)
internal class ZeroNormalizationInspection : ExpressionInspection(ExpressionIssue.NORMALIZE)
internal class SaturateComparisonInspection : ExpressionInspection(ExpressionIssue.SATURATE)
internal class OverwrittenLocalInspection : ExpressionInspection(ExpressionIssue.OVERWRITE)
