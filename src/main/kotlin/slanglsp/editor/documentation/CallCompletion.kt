package slanglsp.editor.documentation

import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.platform.lsp.api.customization.LspCompletionSupport
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind

internal class CallCompletion : LspCompletionSupport() {
    override fun renderLookupElement(item: CompletionItem, presentation: LookupElementPresentation) {
        super.renderLookupElement(item, presentation)
        if (item.kind !in callables) {
            return
        }
        val signature = item.detail?.trim()?.lineSequence()?.joinToString(" ") { it.trim() }
            ?.takeIf { '(' in it } ?: return
        // The platform rerenders with the resolved completion item. Keep its insertion and lookup text unchanged.
        presentation.typeText = signature
        presentation.isTypeGrayed = false
    }

    private companion object {
        val callables = setOf(CompletionItemKind.Function, CompletionItemKind.Method, CompletionItemKind.Constructor)
    }
}
