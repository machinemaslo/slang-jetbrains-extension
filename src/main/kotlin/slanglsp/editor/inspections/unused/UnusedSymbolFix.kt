package slanglsp.editor.inspections.unused

import com.intellij.codeInspection.BatchQuickFix
import com.intellij.codeInspection.CommonProblemDescriptor
import com.intellij.codeInspection.IntentionAndQuickFixAction
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.platform.util.progress.reportProgress
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.editor.inspections.BatchInspectionResults

/** Allows inspection results to submit all verified removals to one cancellable task. */
internal abstract class UnusedSymbolFix(
    protected val input: UnusedSymbolsAnnotator.Source,
    protected val candidate: UnusedSymbolsAnnotator.Candidate,
) : IntentionAndQuickFixAction(), BatchQuickFix {
    private data class Request(
        val descriptor: CommonProblemDescriptor,
        val fix: UnusedSymbolFix,
        val pointer: SmartPsiElementPointer<PsiElement>,
    )

    final override fun getName(): String = candidate.removalText()

    final override fun getFamilyName(): String = SlangBundle.message("unused.remove")

    final override fun startInWriteAction(): Boolean = false

    protected fun current(): Boolean = input.isCurrent() && input.file.isWritable && input.document.isWritable

    final override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean =
        file === input.file && current() && !DumbService.isDumb(project)

    final override fun applyFix(project: Project, file: PsiFile?, editor: Editor?) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        if (!isAvailable(project, editor, file)) return

        val tasks = project.service<EditorAnalysisTasks>()
        tasks.launchBatch(text) {
            run(tasks, project, batch = editor == null)
        }
    }

    final override fun applyFix(
        project: Project,
        descriptors: Array<out CommonProblemDescriptor>,
        psiElementsToIgnore: MutableList<PsiElement>,
        refreshViews: Runnable?,
    ) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val requests = descriptors.mapNotNull { descriptor ->
            val element = (descriptor as? ProblemDescriptor)?.psiElement ?: return@mapNotNull null
            val fix = descriptor.fixes?.firstNotNullOfOrNull { it as? UnusedSymbolFix } ?: return@mapNotNull null
            if (!element.textMatches(fix.candidate.name)) return@mapNotNull null
            Request(descriptor, fix, SmartPointerManager.createPointer(element))
        }
        if (requests.isEmpty()) return

        val tasks = project.service<EditorAnalysisTasks>()
        tasks.launchBatch(SlangBundle.message("unused.removing.symbols")) {
            var applied = 0
            reportProgress(requests.size) { reporter ->
                for (request in requests) {
                    reporter.itemStep(request.fix.text) {
                        val fix = runInterruptible(Dispatchers.IO) { currentFix(request) }
                        if (fix?.run(tasks, project, batch = true) { BatchInspectionResults.resolve(request.descriptor) } == true) {
                            applied++
                        }
                    }
                }
            }
            if (applied == descriptors.size && refreshViews != null) {
                withContext(Dispatchers.EDT) {
                    if (!project.isDisposed) refreshViews.run()
                }
            }
        }
    }

    protected abstract suspend fun run(
        tasks: EditorAnalysisTasks,
        project: Project,
        batch: Boolean,
        onApplied: () -> Unit = {},
    ): Boolean

    private fun currentFix(request: Request): UnusedSymbolFix? {
        val fix = request.fix
        val expected = fix.candidate
        val stillCurrent = runReadActionBlocking {
            fix.current() && request.pointer.element?.let {
                it.textOffset == expected.range.startOffset && it.textMatches(expected.name)
            } == true
        }
        if (stillCurrent) return fix

        val annotator = UnusedSymbolsAnnotator()
        val (fresh, offset) = runReadActionBlocking {
            val element = request.pointer.element?.takeIf { it.textMatches(expected.name) && it.isWritable }
                ?: return@runReadActionBlocking null
            val source = annotator.collectInformation(element.containingFile) ?: return@runReadActionBlocking null
            source to element.textOffset
        } ?: return null

        // A preceding fix can shift the declarator or change its usages. Rebuild stale plans against the new snapshot.
        return annotator.refreshFix(fresh, expected, offset)
    }
}
