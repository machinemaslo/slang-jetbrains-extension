package slanglsp.editor.inspections

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiFile
import org.jetbrains.annotations.Nls
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.RuntimeSnapshot

internal abstract class PipelineInspection : LocalInspectionTool() {
    abstract fun inspect(holder: ProblemsHolder, snapshot: RuntimeSnapshot)

    final override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor>? {
        val runtime = file.project.service<RuntimeIndex>()
        val snapshot = runtime.snapshot
        if (snapshot.fragments.isEmpty()) return null
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        inspect(holder, snapshot)
        return if (snapshot === runtime.snapshot) holder.resultsArray else null
    }
}

internal fun ProblemsHolder.reportAt(offset: Int, name: String, @Nls description: String) {
    val element = file.findElementAt(offset) ?: return
    if (element.textOffset == offset && element.textMatches(name)) registerProblem(element, description)
}

internal fun PsiFile.currentText(): CharSequence =
    virtualFile?.let { FileDocumentManager.getInstance().getCachedDocument(it)?.immutableCharSequence } ?: viewProvider.contents
