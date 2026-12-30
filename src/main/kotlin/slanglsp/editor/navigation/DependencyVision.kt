package slanglsp.editor.navigation

import com.intellij.codeInsight.CodeInsightBundle
import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.settings.PlatformCodeVisionIds
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.find.findUsages.PsiElement2UsageTargetAdapter
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.usageView.UsageInfo
import com.intellij.usages.FindUsagesProcessPresentation
import com.intellij.usages.UsageSearcher
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import slanglsp.SlangBundle.message
import slanglsp.language.SlangLanguage
import slanglsp.language.dependencies.ShaderDependencies
import slanglsp.language.directiveAwareTokens

/** Count direct dependencies once per file, keeping individual import sites for navigation. */
internal class DependencyVision : DaemonBoundCodeVisionProvider {
    override val id = "slang.dependencies"
    override val groupId = PlatformCodeVisionIds.USAGES.key
    override val name get() = CodeInsightBundle.message("settings.inlay.hints.usages")
    override val defaultAnchor = CodeVisionAnchorKind.Top
    override val relativeOrderings = emptyList<CodeVisionRelativeOrdering>()

    override fun computeForEditor(editor: Editor, file: PsiFile): List<Pair<TextRange, CodeVisionEntry>> {
        if (file.language !== SlangLanguage.INSTANCE || !file.isValid || editor.isDisposed || DumbService.isDumb(file.project)) {
            return emptyList()
        }
        val document = editor.document
        if (!PsiDocumentManager.getInstance(file.project).isCommitted(document)) return emptyList()
        val stamp = document.modificationStamp
        val first = directiveAwareTokens(document.immutableCharSequence).firstOrNull() ?: return emptyList()
        val count = ShaderDependencies.directImporters(file).mapTo(hashSetOf()) { it.file }.size
        if (count == 0) return emptyList()

        val source = SmartPointerManager.createPointer(file)
        val label = message("vision.dependents", count)
        val hint = ClickableTextCodeVisionEntry(label, id, { _, target ->
            if (!target.isDisposed && target.document.modificationStamp == stamp && !DumbService.isDumb(source.project)) {
                showDependents(source)
            }
        })
        return listOf(TextRange(first.start, first.end) to hint)
    }

    private fun showDependents(source: SmartPsiElementPointer<PsiFile>) {
        val project = source.project
        if (project.isDisposed) return
        val file = source.element ?: return
        val filename = file.name
        val view = UsageViewPresentation().apply {
            tabText = message("dependencies.results", filename)
            searchString = filename
        }
        val process = FindUsagesProcessPresentation(view).apply { isShowPanelIfOnlyOneUsage = false }
        UsageViewManager.getInstance(project).searchAndShowUsages(
            arrayOf(PsiElement2UsageTargetAdapter(file, false)), { dependentUsages(source) }, process, view, null,
        )
    }
}

/** Re-resolve on click and on Find reruns so edits in other files don't leave stale offsets. */
internal fun dependentUsages(source: SmartPsiElementPointer<PsiFile>) = UsageSearcher { processor ->
    val project = source.project
    val usages = runReadActionBlocking {
        val file = source.element ?: return@runReadActionBlocking emptyList()
        if (DumbService.isDumb(project)) return@runReadActionBlocking emptyList()
        val manager = PsiManager.getInstance(project)
        val documents = PsiDocumentManager.getInstance(project)
        ShaderDependencies.directImporters(file).mapNotNull { site ->
            ProgressManager.checkCanceled()
            val importer = manager.findFile(site.file) ?: return@mapNotNull null
            if (documents.getCachedDocument(importer)?.let(documents::isCommitted) == false) return@mapNotNull null
            val end = site.offset + site.length
            if (end > importer.textLength) return@mapNotNull null
            UsagePositionPresentation(UsageInfo(importer, site.offset, end))
        }
    }
    for (usage in usages) {
        ProgressManager.checkCanceled()
        if (!processor.process(usage)) break
    }
}
