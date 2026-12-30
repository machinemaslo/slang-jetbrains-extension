package slanglsp.editor.navigation.impact

import com.intellij.codeInsight.CodeInsightBundle
import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.settings.PlatformCodeVisionIds
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.ui.awt.RelativePoint
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle.message
import slanglsp.language.SlangLanguage

internal class ImpactVision : DaemonBoundCodeVisionProvider {
    override val id = "slang.impact"
    override val groupId = PlatformCodeVisionIds.USAGES.key
    override val name get() = CodeInsightBundle.message("settings.inlay.hints.usages")
    override val defaultAnchor = CodeVisionAnchorKind.Top
    override val relativeOrderings = emptyList<CodeVisionRelativeOrdering>()

    override fun computeForEditor(editor: Editor, file: PsiFile): List<Pair<TextRange, CodeVisionEntry>> {
        if (file.language !== SlangLanguage.INSTANCE || !file.isValid || editor.isDisposed) return emptyList()
        val analysis = file.project.service<ImpactAnalysis>()
        val snapshot = analysis.snapshot(file, editor.document) ?: return emptyList()
        val hint = snapshot.hint ?: return emptyList()
        val entry = ClickableTextCodeVisionEntry(hint.label, id, { event, target ->
            fun current() = !target.isDisposed && analysis.current(file, target.document, snapshot)
            if (current()) {
                val choices = ShaderChoices(hint, ::current) {
                    analysis.showUsages(file, target.document, snapshot)
                }
                val popup = JBPopupFactory.getInstance().createListPopup(choices)
                if (event != null) popup.show(RelativePoint(event)) else popup.showInBestPositionFor(target)
            }
        })
        return listOf(hint.range to entry)
    }
}

private val ImpactHint.label: @Nls String
    get() = if (hasCompilerDependencies) {
        message("vision.impact.compilation", items.size)
    } else {
        message("vision.impact.file", items.size)
    }

internal class ShaderChoices(
    private val hint: ImpactHint,
    private val current: () -> Boolean,
    private val showUsages: () -> Unit,
) : BaseListPopupStep<Int>(hint.label, buildList {
    addAll(hint.items.indices)
    if (hint.items.any { it.file !in hint.compilationOnly }) add(hint.items.size)
}) {
    override fun isSpeedSearchEnabled() = true
    override fun getIconFor(value: Int) = hint.items.getOrNull(value)?.getIcon(false) ?: AllIcons.Actions.Find

    override fun getTextFor(value: Int): String {
        val item = hint.items.getOrNull(value) ?: return message("vision.impact.find")
        val text = "${item.presentableText}  ${item.locationString}"
        return if (item.file in hint.compilationOnly) message("vision.impact.depfile", text) else text
    }

    override fun onChosen(selectedValue: Int, finalChoice: Boolean): PopupStep<*>? = doFinalStep {
        if (!current()) return@doFinalStep
        val item = hint.items.getOrNull(selectedValue)
        if (item == null) showUsages() else item.navigate(true)
    }
}
