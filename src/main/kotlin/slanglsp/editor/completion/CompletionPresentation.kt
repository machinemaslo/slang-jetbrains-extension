package slanglsp.editor.completion

import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.platform.lsp.api.customization.LspCompletionSupport
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.InsertTextFormat
import slanglsp.editor.initializers.BraceInitializers
import slanglsp.language.CallSite
import slanglsp.language.firstArgumentOffset

internal class CompletionPresentation : LspCompletionSupport() {
    override fun createLookupElement(parameters: CompletionParameters, item: CompletionItem): LookupElement? {
        val element = super.createLookupElement(parameters, item)
        if (item.kind !in callableKinds || item.insertTextFormat == InsertTextFormat.Snippet || element !is LookupElementBuilder) {
            return element
        }
        return element.withInsertHandler(::insertCallParentheses)
    }

    override fun shouldRunCodeCompletion(parameters: CompletionParameters): Boolean {
        if (parameters.isAutoPopup) {
            val file = parameters.originalFile
            val offset = parameters.offset
            val opening = CallSite.at(file, offset)?.openingOffset ?: BraceInitializers.slotAt(file, offset)?.opening
            if (opening != null) {
                val first = firstArgumentOffset(file, opening)
                // A bare delimiter should show Parameter Info, not a symbol list.
                if (first == null || first >= offset) {
                    return false
                }
            }
        }
        return super.shouldRunCodeCompletion(parameters)
    }

    // Resolve missing details for Quick Documentation without requesting them for every lookup row.
    override fun shouldResolveCompletionItem(completionItem: CompletionItem): Boolean = false
}

private val callableKinds = setOf(CompletionItemKind.Function, CompletionItemKind.Method, CompletionItemKind.Constructor)
