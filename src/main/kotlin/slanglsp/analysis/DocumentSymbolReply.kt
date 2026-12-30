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
    return if (text.hasSourceName(start, spelling)) start + spelling.length else -1
}

/** A moving navigation range may now point inside a longer identifier after an edit. */
internal fun CharSequence.hasSourceName(start: Int, spelling: String): Boolean {
    if (start < 0 || spelling.isEmpty() || !startsWith(spelling, start)) return false
    val end = start + spelling.length
    if (start > 0 && spelling.first().isNameCharacter() && this[start - 1].isNameCharacter()) return false
    if (end < length && spelling.last().isNameCharacter() && this[end].isNameCharacter()) return false
    return true
}

private fun Char.isNameCharacter(): Boolean = isLetterOrDigit() || this == '_'
