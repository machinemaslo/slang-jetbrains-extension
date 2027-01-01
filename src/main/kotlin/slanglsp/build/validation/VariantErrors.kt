package slanglsp.build.validation

import com.intellij.icons.AllIcons
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.ui.awt.RelativePoint
import java.awt.event.MouseEvent
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.highlighting.branches.BranchHighlights
import slanglsp.language.Directive
import slanglsp.language.PreprocessorDirectives

internal data class VariantError(val variant: ShaderVariant, val issue: ShaderDiagnostic)

/** Only mark an arm when both compiler runs provide evidence for this exact snapshot. */
internal fun annotateVariantErrors(file: PsiFile, document: Document, errors: List<VariantError>, holder: AnnotationHolder) {
    val project = file.project
    val source = file.virtualFile ?: return
    if (!ProjectTrust.isTrusted(project) || !source.isInLocalFileSystem) return
    val cache = project.getServiceIfCreated(BranchHighlights::class.java) ?: return
    val stamp = document.modificationStamp
    val entry = cache.entry(file, stamp, source.toNioPath().normalize())
    val inactive = cache.cached(entry) ?: return
    if (inactive.isEmpty() || !cache.current(file, entry)) return
    val directives = PreprocessorDirectives.scan(document, stamp, document.immutableCharSequence).completeDirectives ?: return
    val grouped = linkedMapOf<Int, MutableSet<VariantError>>()
    for (error in errors) {
        val offset = document.diagnosticOffset(error.issue.line, error.issue.column) ?: continue
        val hash = inactiveDirective(offset, inactive, directives) ?: continue
        grouped.getOrPut(hash) { linkedSetOf() }.add(error)
    }
    for ((hash, group) in grouped) {
        holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(TextRange.from(hash, 1))
            .gutterIconRenderer(VariantErrorMarker(group.toList(), stamp)).create()
    }
}

internal fun inactiveDirective(offset: Int, inactive: List<TextRange>, directives: List<Directive>): Int? {
    if (inactive.none { it.containsOffset(offset) && offset < it.endOffset }) return null
    val stack = ArrayDeque<Int>()
    for ((name, start, hash) in directives) {
        if (start > offset) break
        when (name) {
            "if", "ifdef", "ifndef" -> stack.addLast(hash)
            "else", "elif" -> {
                stack.removeLastOrNull() ?: return null
                stack.addLast(hash)
            }
            "endif" -> stack.removeLastOrNull() ?: return null
        }
    }
    return stack.lastOrNull()
}

private data class VariantErrorMarker(val errors: List<VariantError>, val stamp: Long) : GutterIconRenderer() {
    override fun getIcon() = AllIcons.General.Warning

    override fun getTooltipText() = message(
        "build.validation.inactive", errors.joinToString { "${it.variant.name}: ${it.issue.message}" },
    )

    override fun isNavigateAction() = true

    override fun getClickAction() = object : AnAction() {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun actionPerformed(event: AnActionEvent) {
            val popup = JBPopupFactory.getInstance().createActionGroupPopup(
                null, popupMenuActions, event.dataContext, JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false,
            )
            val mouse = event.inputEvent as? MouseEvent
            if (mouse != null) popup.show(RelativePoint(mouse)) else popup.showInBestPositionFor(event.dataContext)
        }
    }

    override fun getPopupMenuActions() = DefaultActionGroup().apply {
        for (error in errors) {
            add(VariantErrorAction(error, stamp, switch = false))
            add(VariantErrorAction(error, stamp, switch = true))
        }
    }
}

private class VariantErrorAction(private val error: VariantError, private val stamp: Long, private val switch: Boolean) : AnAction(
    if (switch) message("build.validation.switch", error.variant.name, error.issue.line)
    else message("build.validation.jump", error.variant.name, error.issue.line, error.issue.message),
) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val issue = error.issue
        val source = issue.file?.takeIf { it.isValid } ?: return
        if (FileDocumentManager.getInstance().getCachedDocument(source)?.modificationStamp != stamp) return
        if (!ProjectTrust.isTrusted(project)) return
        val validation = project.service<ShaderValidation>()
        val settings = project.service<ShaderBuildSettings>()
        val options = settings.options
        if (error.variant !in options.variants || error.variant == options.active) return
        if (error !in validation.variantErrors(source) || validation.results(source).none {
                (it.explicit || options.validation == ValidationMode.SAVE_ALL) && it.variant == error.variant &&
                    it.state == ValidationState.FAILED && issue in it.result?.diagnostics.orEmpty()
            }
        ) return
        if (switch) {
            settings.options = options.copy(selected = error.variant.name)
        }
        OpenFileDescriptor(project, source, issue.line - 1, issue.column - 1).navigate(true)
    }
}
