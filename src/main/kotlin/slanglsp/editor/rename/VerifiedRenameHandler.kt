package slanglsp.editor.rename

import com.intellij.ide.TitledHandler
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.project.DumbService.Companion.isDumb
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.platform.util.progress.reportProgress
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.refactoring.rename.RenameHandler
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.usages.*
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.editor.inspections.BatchFixSummary
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLanguage
import slanglsp.server.BuiltinFiles.BuiltinFile

/** Verified project-local rename. */
class VerifiedRenameHandler : RenameHandler, TitledHandler {
    override fun isAvailableOnDataContext(context: DataContext): Boolean {
        val project = CommonDataKeys.PROJECT.getData(context)

        if (project == null || project.isDisposed || isDumb(project)) {
            return false
        }
        val file = CommonDataKeys.PSI_FILE.getData(context)

        return RenameUi.target(file, CommonDataKeys.EDITOR.getData(context)) != null
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?, context: DataContext) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val element: PsiElement = RenameUi.target(file, editor) ?: return

        val name = element.text
        val dialog = RenameDialog(project, name)
        if (!dialog.showAndGet()) {
            return
        }
        val replacement = dialog.replacement()
        val previewRequested = dialog.previewRequested()
        val pointer = SmartPointerManager.createPointer<PsiElement?>(element)
        RenameUi.queueRename(project, replacement, previewRequested) { pointer.element }
    }

    override fun invoke(project: Project, elements: Array<PsiElement?>, context: DataContext) {
        val editor = CommonDataKeys.EDITOR.getData(context)
        val file = CommonDataKeys.PSI_FILE.getData(context)

        if (editor != null && file != null) {
            invoke(project, editor, file, context)
        }
    }

    override fun getActionTitle(): String {
        return SlangBundle.message("rename.rename.slang.symbol")
    }

    internal object RenameUi {
        data class Request(
            val replacement: String,
            val onApplied: Runnable? = null,
            val symbol: BatchFixSummary.Symbol = BatchFixSummary.Symbol(replacement),
            val alreadyApplied: () -> Boolean = { false },
            val marker: RangeMarker? = null,
            val resolve: () -> PsiElement?,
        )

        fun queueRename(project: Project, replacement: String?, previewRequested: Boolean, resolve: () -> PsiElement?) {
            project.service<EditorAnalysisTasks>().launch(
                SlangBundle.message("rename.verifying.slang.rename"),
                onFailure = { failure ->
                    showError(
                        project, failure.message ?: SlangBundle.message("rename.slangd.could.not.verify.the.rename"))
                },
                serial = true,
                compute = { collectPlan(replacement, resolve) }) { plan ->
                    try {
                        finishRename(project, plan, previewRequested)
                    } catch (failure: IllegalStateException) {
                        showError(project, failure.message)
                    }
                }
        }

        fun queueBatch(project: Project, requests: List<Request>, onApplied: Runnable?) {
            if (requests.isEmpty()) return

            val title = if (requests.size == 1) {
                SlangBundle.message("rename.verifying.slang.rename")
            } else {
                SlangBundle.message("rename.verifying.slang.renames")
            }
            project.service<EditorAnalysisTasks>().launchBatch(title) {
                val changed = linkedSetOf<Document>()
                val unresolved = mutableListOf<BatchFixSummary.Unresolved>()
                var applied = 0
                try {
                    val batch = runInterruptible(Dispatchers.IO) { IndependentRenameBatch.collect(project, requests) }
                    if (batch != null) {
                        withContext(Dispatchers.EDT) {
                            val documents = batch.apply()
                            if (documents != null) {
                                changed.addAll(documents)
                                applied = requests.size
                                requests.forEach { it.onApplied?.run() }
                            }
                        }
                    }
                    if (applied == 0) {
                        reportProgress(requests.size) { reporter ->
                            for (request in requests) {
                                reporter.itemStep(SlangBundle.message("naming.rename", request.replacement)) {
                                    try {
                                        // A merged namespace (or duplicate inspection result) can already
                                        // have been updated by an earlier verified plan in this batch.
                                        if (readAction { request.alreadyApplied() }) {
                                            withContext(Dispatchers.EDT) { request.onApplied?.run() }
                                            applied++
                                            return@itemStep
                                        }
                                        val plan = runInterruptible(Dispatchers.IO) {
                                            collectPlan(request.replacement, request.resolve)
                                        }
                                        val renamed = finishBatchRename(project, plan) {
                                            changed.addAll(plan.applyAndCollectDocuments())
                                            request.onApplied?.run()
                                        }
                                        if (renamed) {
                                            applied++
                                        } else {
                                            unresolved.add(BatchFixSummary.Unresolved(
                                                request.symbol, SlangBundle.message("batch.fix.preview.dismissed"),
                                            ))
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        unresolved.add(BatchFixSummary.Unresolved(
                                            request.symbol,
                                            failure.message ?: SlangBundle.message("rename.slangd.could.not.verify.the.rename"),
                                        ))
                                    }
                                }
                            }
                        }
                    }
                    withContext(Dispatchers.EDT) {
                        if (!project.isDisposed) {
                            if (applied == requests.size) onApplied?.run()
                            BatchFixSummary.show(project, applied, unresolved)
                        }
                    }
                } finally {
                    requests.forEach { it.marker?.dispose() }
                    if (changed.isNotEmpty()) {
                        // Already applied renames still need regeneration even when the remaining batch is canceled.
                        withContext(Dispatchers.EDT + NonCancellable) {
                            if (!project.isDisposed) project.service<ReflectionRenameRegeneration>().renamed(changed)
                        }
                    }
                }
            }
        }

        private fun collectPlan(replacement: String?, resolve: () -> PsiElement?): RenamePlan {
            val source = checkNotNull(runReadActionBlocking(resolve)) {
                SlangBundle.message("rename.the.symbol.changed.run.rename.again")
            }
            return RenamePlan.collect(source, replacement)
        }

        private suspend fun finishBatchRename(project: Project, plan: RenamePlan, apply: () -> Unit): Boolean {
            val job = currentCoroutineContext().job
            val completed = CompletableDeferred<Boolean>()
            var preview: UsageView? = null
            try {
                val applied = withContext(Dispatchers.EDT) {
                    if (project.isDisposed) return@withContext false
                    if (!plan.requiresPreview()) {
                        apply()
                        return@withContext true
                    }

                    // Finish each rename before verifying the next against the new document revisions.
                    val view = showPreview(project, plan, canApply = { job.isActive }) {
                        apply()
                        completed.complete(true)
                    }
                    preview = view
                    Disposer.register(view) { completed.complete(false) }
                    false
                }
                return if (preview == null) applied else completed.await()
            } finally {
                if (!completed.isCompleted) {
                    preview?.let { view ->
                        withContext(Dispatchers.EDT + NonCancellable) {
                            if (!project.isDisposed && !completed.isCompleted) view.close()
                        }
                    }
                }
            }
        }

        fun target(file: PsiFile?, editor: Editor?): PsiElement? {
            if (file == null ||
                editor == null ||
                editor.isDisposed ||
                file.language !== SlangLanguage.INSTANCE ||
                file.virtualFile is BuiltinFile ||
                !file.isWritable) {
                return null
            }
            val offset = editor.caretModel.offset
            var element = file.findElementAt(offset)

            if (!isSlangIdentifier(element) && offset > 0) {
                element = file.findElementAt(offset - 1)
            }

            return if (isSlangIdentifier(element)) element else null
        }

        internal fun finishRename(project: Project, plan: RenamePlan, previewRequested: Boolean) {
            if (previewRequested || plan.requiresPreview()) {
                showPreview(project, plan)
            } else {
                plan.apply()
            }
        }

        private fun showPreview(
            project: Project,
            plan: RenamePlan,
            canApply: () -> Boolean = { true },
            apply: () -> Unit = plan::apply,
        ): UsageView {
            val presentation = UsageViewPresentation()
            presentation.tabText = SlangBundle.message("rename.tab", plan.oldName)
            presentation.tabName = SlangBundle.message("rename.command", plan.oldName, plan.newName)
            presentation.codeUsagesString = SlangBundle.message("rename.verified.occurrences.including.declaration")
            val usages = plan.usages().map { UsageInfo2UsageAdapter(it) }.toTypedArray<Usage>()
            val view = UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, usages, presentation)
            view.setAdditionalComponent(
                JLabel(
                    SlangBundle.message(
                        "rename.project.slang.files.only.inactive.code.and.name.conflicts.cannot.be.checked.by.this.fallback")))
            view.addPerformOperationAction(
                Runnable {
                    if (!canApply()) return@Runnable
                    if (view.excludedUsages.isNotEmpty()) {
                        showError(
                            project,
                            SlangBundle.message("rename.include.every.verified.occurrence.before.renaming.the.symbol"))
                        return@Runnable
                    }
                    try {
                        apply()
                        view.close()
                    } catch (failure: IllegalStateException) {
                        showError(project, failure.message)
                    }
                },
                SlangBundle.message("rename.tab", plan.oldName),
                SlangBundle.message("rename.files.changed.run.rename.again"),
                SlangBundle.message("rename.action"),
                false)
            return view
        }

        fun showError(project: Project, message: String?) {
            Messages.showErrorDialog(project, message, SlangBundle.message("rename.cannot.rename.slang.symbol"))
        }
    }
}

/** Explicit preview is available without making it a mandatory second confirmation. */
private class RenameDialog(project: Project, private val oldName: String) : DialogWrapper(project) {
    private val name: JBTextField = JBTextField(oldName, 30)
    private var previewRequested = false
    private val preview: Action =
        object : AbstractAction(SlangBundle.message("rename.preview")) {
            override fun actionPerformed(event: ActionEvent?) {
                if (doValidate() == null) {
                    previewRequested = true
                    close(OK_EXIT_CODE)
                }
            }
        }

    init {
        title = SlangBundle.message("rename.rename.slang.symbol")
        setOKButtonText(SlangBundle.message("rename.action"))
        init()
        name.selectAll()
        name.document.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(event: DocumentEvent) {
                    updateActions()
                }
            })
        updateActions()
    }

    private fun updateActions() {
        val valid = doValidate() == null
        isOKActionEnabled = valid
        preview.isEnabled = valid
    }

    fun replacement(): String? {
        return name.getText()
    }

    fun previewRequested(): Boolean {
        return previewRequested
    }

    override fun doValidate(): ValidationInfo? {
        if (!RenamePlan.validName(replacement())) {
            return ValidationInfo(
                SlangBundle.message("rename.enter.a.slang.identifier.not.a.keyword.or.built.in.type"), name)
        }
        return if (oldName == replacement())
            ValidationInfo(SlangBundle.message("rename.choose.a.different.identifier"), name)
        else null
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(0, JBUI.scale(8)))
        panel.add(JBLabel(SlangBundle.message("rename.prompt", oldName)), BorderLayout.NORTH)
        panel.add(name, BorderLayout.CENTER)
        return panel
    }

    override fun getPreferredFocusedComponent(): JComponent {
        return name
    }

    override fun createActions(): Array<Action?> {
        return arrayOf(okAction, preview, cancelAction)
    }
}
