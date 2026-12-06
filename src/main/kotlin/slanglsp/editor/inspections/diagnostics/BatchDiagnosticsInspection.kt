package slanglsp.editor.inspections.diagnostics

import com.intellij.codeInspection.ExternalAnnotatorInspectionVisitor
import com.intellij.codeInspection.GlobalInspectionContext
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ex.ExternalAnnotatorBatchInspection
import com.intellij.codeInspection.ex.GlobalInspectionContextBase
import com.intellij.lang.ExternalLanguageAnnotators
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiFile
import slanglsp.language.SlangLanguage

private val diagnosticsRun = Key.create<BatchDiagnostics.Run>("slang.batch.diagnostics.run")

/** Runs through Inspect Code and the IDE's Analyze Code commit check. */
class BatchDiagnosticsInspection : LocalInspectionTool(), ExternalAnnotatorBatchInspection {
    override fun getShortName(): String {
        return ID
    }

    override fun initialize(context: GlobalInspectionContext) {
        super.initialize(context)
        context.putUserData(diagnosticsRun, BatchDiagnostics.Run())
    }

    override fun checkFile(
        file: PsiFile,
        context: GlobalInspectionContext,
        manager: InspectionManager,
    ): Array<ProblemDescriptor> {
        if (!runReadActionBlocking { accepts(file) }) {
            return ProblemDescriptor.EMPTY_ARRAY
        }
        val run = synchronized(context) {
            context.getUserData(diagnosticsRun) ?: BatchDiagnostics.Run().also { context.putUserData(diagnosticsRun, it) }
        }
        val inspection = context as? GlobalInspectionContextBase
        val ownership = inspection?.currentScope?.let { scope ->
            BatchDiagnostics.Ownership(scope) { owner ->
                scope.contains(owner.virtualFile) && inspection.isToCheckFile(owner, this) && accepts(owner)
            }
        }
        val annotator = BatchDiagnosticsAnnotator(run, ownership)
        return ExternalAnnotatorInspectionVisitor.checkFileWithExternalAnnotator(file, manager, false, annotator)
    }

    private fun accepts(file: PsiFile): Boolean =
        file.language === SlangLanguage.INSTANCE &&
            ExternalLanguageAnnotators.allForFile(file.language, file).any { it is BatchDiagnosticsAnnotator }

    companion object {
        const val ID: String = "SlangBatchDiagnostics"
    }
}
