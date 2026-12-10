package slanglsp.editor.inspections

import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.components.JBLabel
import com.intellij.usageView.UsageInfo
import com.intellij.usages.TextChunk
import com.intellij.usages.Usage
import com.intellij.usages.UsageInfo2UsageAdapter
import com.intellij.usages.UsageInfoAdapter
import com.intellij.usages.UsagePresentation
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import com.intellij.usages.impl.rules.FileGroupingRule.FileUsageGroup
import com.intellij.usages.rules.MergeableUsage
import com.intellij.usages.rules.SingleParentUsageGroupingRule
import com.intellij.usages.rules.UsageGroupingRule
import com.intellij.usages.rules.UsageGroupingRuleProvider
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle.message

/** Displays the pending symbols in the IDE's native usage view and source preview. */
internal object BatchFixSummary {
    data class Symbol(val name: String, val pointer: SmartPsiElementPointer<PsiElement>? = null)

    data class Unresolved(val symbol: Symbol, @Nls val reason: String = message("batch.fix.unverified"))

    fun show(project: Project, applied: Int, unresolved: List<Unresolved>) {
        if (unresolved.isEmpty() || project.isDisposed) return

        val title = message("batch.fix.summary.title")
        val presentation = UsageViewPresentation().apply {
            tabText = title
            tabName = title
            searchString = title
            targetsNodeText = null
            isNonCodeUsageAvailable = false
            isExcludeAvailable = false
            isMergeDupLinesAvailable = false
        }
        val reasons = unresolved.mapTo(linkedSetOf(), Unresolved::reason)
        val commonReason = reasons.singleOrNull()
        val unverified = message("batch.fix.unverified")
        val note = commonReason ?: message("batch.fix.summary.other.unverified").takeIf { unverified in reasons }

        val rows = runReadActionBlocking {
            unresolved.map { entry ->
                val detail = entry.reason.takeUnless { it == commonReason || it == unverified }
                val element = entry.symbol.pointer?.element?.takeIf { it.isValid && it.textMatches(entry.symbol.name) }
                if (element == null) {
                    MissingSymbol(entry.symbol.name, detail)
                } else {
                    LocatedSymbol(UsageInfo(element), entry.symbol.name, detail)
                }
            }
        }.toTypedArray<Usage>()
        val view = UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, rows, presentation)
        val count = message("batch.fix.summary.count", applied, unresolved.size)
        view.setAdditionalComponent(JBLabel(if (note == null) count else message("batch.fix.summary.details", count, note)))
    }

    // Expose the UsageInfo for the native source preview without opting into module or directory grouping.
    internal class LocatedSymbol private constructor(
        private val adapter: SummaryAdapter,
        name: String,
        @Nls private val detail: String?,
    ) : UsageInfoAdapter by adapter, UiDataProvider by adapter, UsagePresentation {
        constructor(info: UsageInfo, name: String, @Nls detail: String?) : this(SummaryAdapter(info), name, detail)

        val file: VirtualFile? = adapter.file
        private val chunks = adapter.sourceText().takeIf { text -> text.any { it.text.isNotBlank() } }
            ?: arrayOf(TextChunk(TextAttributes(), name))
        private val row = if (detail == null) chunks else {
            chunks + TextChunk(TextAttributes(), message("batch.fix.summary.reason", detail))
        }

        override fun getPresentation(): UsagePresentation = this
        override fun getText(): Array<TextChunk> = row
        override fun getPlainText(): String = row.joinToString("") { it.text }
        override fun getIcon() = null
        override fun getTooltipText() = detail
        override fun merge(other: MergeableUsage): Boolean = false
        override fun canNavigate(): Boolean = adapter.canNavigate()
        override fun canNavigateToSource(): Boolean = adapter.canNavigateToSource()
        override fun navigate(requestFocus: Boolean) = adapter.navigate(requestFocus)
    }

    private class SummaryAdapter(info: UsageInfo) : UsageInfo2UsageAdapter(info) {
        // The native renderer refreshes the outer presentation, so the delegate's cache is never initialized.
        fun sourceText(): Array<TextChunk> = super.computeText()
    }

    private class MissingSymbol(name: String, @Nls detail: String?) : Usage, UsagePresentation {
        private val label = if (detail == null) name else message("batch.fix.summary.missing", name, detail)

        override fun getPresentation(): UsagePresentation = this
        override fun getPlainText(): String = label
        override fun getText(): Array<TextChunk> = arrayOf(TextChunk(TextAttributes(), label))
        override fun getIcon() = null
        override fun getTooltipText() = null
        override fun isValid(): Boolean = true
        override fun isReadOnly(): Boolean = true
        override fun getLocation() = null
        override fun canNavigate(): Boolean = false
        override fun canNavigateToSource(): Boolean = false
        override fun navigate(requestFocus: Boolean) = Unit
        override fun selectInEditor() = Unit
        override fun highlightInEditor() = Unit
    }
}

/** Groups summary results directly under their source file, regardless of Find's grouping preferences. */
internal class BatchFixSummaryGrouping : UsageGroupingRuleProvider {
    override fun getActiveRules(project: Project): Array<UsageGroupingRule> = arrayOf(
        object : SingleParentUsageGroupingRule(), DumbAware {
            override fun getParentGroupFor(usage: Usage, targets: Array<out UsageTarget>): FileUsageGroup? =
                (usage as? BatchFixSummary.LocatedSymbol)?.file?.let { FileUsageGroup(project, it, true) }
        },
    )
}
