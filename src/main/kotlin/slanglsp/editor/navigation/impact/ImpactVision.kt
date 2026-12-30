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
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.ui.awt.RelativePoint
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle.message
import slanglsp.analysis.hasSourceName
import slanglsp.editor.navigation.shaders.ShaderNavigationItem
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
        return snapshot.hints.map { hint ->
            val entry = ClickableTextCodeVisionEntry(hint.label, id, { event, target ->
                fun current() = !target.isDisposed && analysis.current(file, target.document, snapshot)
                if (current()) {
                    val choices = ShaderChoices(hint, ::current) {
                        analysis.showUsages(file, target.document, snapshot, hint)
                    }
                    val popup = JBPopupFactory.getInstance().createListPopup(choices)
                    if (event != null) popup.show(RelativePoint(event)) else popup.showInBestPositionFor(target)
                }
            })
            hint.range to entry
        }
    }
}

private val ImpactHint.label: @Nls String
    get() = when {
        declaration != null -> message("vision.impact.function", items.size)
        items.any { it.file in compilationOnly } -> message("vision.impact.compilation", items.size)
        else -> message("vision.impact.file", items.size)
    }

private val ImpactHint.title: @Nls String
    get() = when {
        declaration == null -> label
        isFunction -> message("vision.impact.verified", declaration)
        else -> message("vision.impact.references", declaration)
    }

internal class ShaderChoices(
    private val hint: ImpactHint,
    private val current: () -> Boolean,
    private val showUsages: () -> Unit,
) : BaseListPopupStep<Int>(hint.title, buildList {
    addAll(hint.items.indices)
    if (hint.items.any { it.file !in hint.compilationOnly }) add(hint.items.size)
}) {
    override fun isSpeedSearchEnabled() = true
    override fun hasSubstep(selectedValue: Int) = hint.items.getOrNull(selectedValue) in hint.paths
    override fun getIconFor(value: Int) = hint.items.getOrNull(value)?.getIcon(false) ?: AllIcons.Actions.Find

    override fun getTextFor(value: Int): String {
        val item = hint.items.getOrNull(value) ?: return message("vision.impact.find")
        val text = "${item.presentableText}  ${item.locationString}"
        return if (item.file in hint.compilationOnly) message("vision.impact.depfile", text) else text
    }

    override fun onChosen(selectedValue: Int, finalChoice: Boolean): PopupStep<*>? {
        val item = hint.items.getOrNull(selectedValue) ?: return doFinalStep {
            if (current()) showUsages()
        }
        val path = hint.paths[item]
        if (path != null) return PathChoices(item, path.sites(), current)
        return doFinalStep {
            if (current()) item.navigate(true)
        }
    }
}

internal class PathChoices(
    private val entry: ShaderNavigationItem,
    private val sites: List<ImpactSite>,
    private val current: () -> Boolean,
) : BaseListPopupStep<Int>(message("vision.impact.path", entry.name), (0..sites.size).toList()) {
    override fun isSpeedSearchEnabled() = true

    override fun getTextFor(value: Int): String {
        if (value == 0) return "${entry.presentableText}  ${entry.locationString}"
        val site = sites[value - 1]
        val path = site.project.basePath?.let { site.file.path.removePrefix("$it/") } ?: site.file.presentableUrl
        val label = message(
            "vision.impact.site", site.owner, site.target, path, site.line.toString(), site.column.toString(),
        )
        return when (site.access) {
            DirectAccess.READ -> message("vision.impact.read", label)
            DirectAccess.WRITE -> message("vision.impact.write", label)
            null -> label
        }
    }

    override fun onChosen(selectedValue: Int, finalChoice: Boolean): PopupStep<*>? = doFinalStep {
        if (!current()) return@doFinalStep
        if (selectedValue == 0) {
            entry.navigate(true)
        } else {
            val site = sites[selectedValue - 1]
            if (!site.file.isValid) return@doFinalStep
            val document = FileDocumentManager.getInstance().getCachedDocument(site.file)
            if (document == null || document.immutableCharSequence.hasSourceName(site.offset, site.target)) {
                OpenFileDescriptor(site.project, site.file, site.offset).navigate(true)
            }
        }
    }
}
