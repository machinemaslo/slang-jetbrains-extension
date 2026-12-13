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
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.editor.inspections.BatchFixSummary
import slanglsp.editor.inspections.BatchInspectionResults

/** Allows inspection results to submit all verified removals to one cancellable task. */
internal abstract class UnusedSymbolFix(
    protected val input: UnusedSymbolsAnnotator.Source,
    protected val candidate: UnusedSymbolsAnnotator.Candidate,
) : IntentionAndQuickFixAction(), BatchQuickFix {
    private data class Request(
        val descriptor: CommonProblemDescriptor,
        val fix: UnusedSymbolFix,
        val symbol: BatchFixSummary.Symbol,
    )

    final override fun getName(): String = candidate.removalText()

    final override fun getFamilyName(): String = SlangBundle.message("unused.remove")

    final override fun startInWriteAction(): Boolean = false

    protected fun current(): Boolean = input.isCurrent() && input.file.isWritable && input.document.isWritable &&
        candidate.range.startOffset !in observedUses(input.file)

    final override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean =
        file === input.file && current() && !DumbService.isDumb(project)

    final override fun applyFix(project: Project, file: PsiFile?, editor: Editor?) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        if (!isAvailable(project, editor, file)) return

        val tasks = project.service<EditorAnalysisTasks>()
        val rows = BatchInspectionResults.matching(input.file, UnusedSymbolsInspection.ID, setOf(candidate.range.startOffset))
        tasks.launchBatch(text) {
            run(tasks, project, batch = editor == null) { rows.forEach(BatchInspectionResults::resolve) }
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
            val fix = descriptor.fixes?.firstNotNullOfOrNull { it as? UnusedSymbolFix } ?: return@mapNotNull null
            val name = fix.candidate.name
            val pointer = (descriptor as? ProblemDescriptor)?.psiElement
                ?.takeIf { it.isValid && it.textMatches(name) }?.let(SmartPointerManager::createPointer)
            Request(descriptor, fix, BatchFixSummary.Symbol(name, pointer))
        }
        if (requests.isEmpty()) return

        BatchInspectionResults.suppressPrematureSuccess(project)
        val tasks = project.service<EditorAnalysisTasks>()
        tasks.launchBatch(SlangBundle.message("unused.removing.symbols")) {
            var applied = 0
            val unresolved = mutableListOf<BatchFixSummary.Unresolved>()
            reportProgress(requests.size) { reporter ->
                for (request in requests) {
                    reporter.itemStep(request.fix.text) {
                        var reason: String? = null
                        val removed = try {
                            val fix = runInterruptible(Dispatchers.IO) { currentFix(request) }
                            fix?.run(tasks, project, batch = true, onUnverified = { reason = it }) {
                                BatchInspectionResults.resolve(request.descriptor)
                            } == true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            reason = failure.message
                            false
                        }
                        if (removed) {
                            applied++
                        } else {
                            unresolved.add(BatchFixSummary.Unresolved(
                                request.symbol, reason ?: SlangBundle.message("batch.fix.unverified"),
                            ))
                        }
                    }
                }
            }
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed) {
                    if (applied == descriptors.size) refreshViews?.run()
                    BatchFixSummary.show(project, applied, unresolved)
                }
            }
        }
    }

    protected abstract suspend fun run(
        tasks: EditorAnalysisTasks,
        project: Project,
        batch: Boolean,
        onUnverified: ((String) -> Unit)? = null,
        onApplied: () -> Unit = {},
    ): Boolean

    private fun currentFix(request: Request): UnusedSymbolFix? {
        val pointer = request.symbol.pointer ?: return null
        val fix = request.fix
        val expected = fix.candidate
        val stillCurrent = runReadActionBlocking {
            fix.current() && pointer.element?.let {
                it.textOffset == expected.range.startOffset && it.textMatches(expected.name)
            } == true
        }
        if (stillCurrent) return fix

        val annotator = UnusedSymbolsAnnotator()
        val (fresh, offset) = runReadActionBlocking {
            val element = pointer.element?.takeIf { it.textMatches(expected.name) && it.isWritable }
                ?: return@runReadActionBlocking null
            val source = annotator.collectInformation(element.containingFile) ?: return@runReadActionBlocking null
            source to element.textOffset
        } ?: return null

        // A preceding fix can shift the declarator or change its usages. Rebuild stale plans against the new snapshot.
        return annotator.refreshFix(fresh, expected, offset)
    }
}
