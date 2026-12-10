package slanglsp.analysis

import com.intellij.openapi.util.UserDataHolderBase
import org.eclipse.lsp4j.DocumentSymbol

/** Derived analyses share the source revision of the response that produced them. */
internal class DocumentSymbolReply(
    val nested: List<DocumentSymbol>,
    val allHierarchical: Boolean = true,
    // Verified replies have a strong cache owner; live replies are already softly held.
    val declarationFactsBudget: Long? = null,
) : UserDataHolderBase()

/** Some slangd versions extend the selection past the identifier. Validate its spelling in this snapshot. */
internal fun DocumentSymbol.sourceNameEnd(text: CharSequence, start: Int): Int {
    val spelling = name ?: return -1
    if (start < 0 || spelling.isEmpty() || !text.startsWith(spelling, start)) return -1

    val end = start + spelling.length
    if (start > 0 && spelling.first().isNameCharacter() && text[start - 1].isNameCharacter()) return -1
    if (end < text.length && spelling.last().isNameCharacter() && text[end].isNameCharacter()) return -1
    return end
}

private fun Char.isNameCharacter(): Boolean = isLetterOrDigit() || this == '_'
