package slanglsp.editor.completion

import com.intellij.codeInsight.completion.CompletionLocation
import com.intellij.codeInsight.completion.CompletionWeigher
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupElementDecorator
import org.eclipse.lsp4j.CompletionItem

/** The default LSP documentation target reads documentation but omits slangd's signature in detail. */
internal class CompletionLookupElement private constructor(element: LookupElement, private val item: CompletionItem) :
    LookupElementDecorator<LookupElement>(element) {

    // The IDE can now use our lookup documentation provider instead of the delegate's target.
    override fun getObject(): CompletionItem = item

    companion object {
        fun wrap(element: LookupElement): LookupElement {
            val item = element.`as`(LookupElementBuilder::class.java)?.`object` as? CompletionItem ?: return element
            return CompletionLookupElement(element, item)
        }
    }
}

/** Preserve the server's sortText order when the native weigher cannot see the delegate's object. */
internal class CompletionSortWeigher : CompletionWeigher() {
    override fun weigh(element: LookupElement, location: CompletionLocation): Comparable<*>? =
        element.`as`(CompletionLookupElement::class.java)?.`object`?.sortText?.let(::SortText)

    private data class SortText(val text: String) : Comparable<SortText> {
        override fun compareTo(other: SortText): Int = other.text.compareTo(text)
    }
}
