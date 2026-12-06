package slanglsp.language.generics

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.tree.IElementType
import slanglsp.language.SlangLexer
import slanglsp.language.SourceEdit

/** Reuses lexer results between immutable editor snapshots. */
internal class GenericSource private constructor(
    private val text: CharSequence,
    val tokens: GenericTokens,
    previousContext: GenericContext? = null,
) {
    constructor(text: CharSequence) : this(text, GenericTokens.lex(text))

    val context = previousContext ?: GenericContext(text, tokens)

    val isLarge: Boolean get() = tokens.size >= LARGE_TOKEN_COUNT || text.length >= LARGE_TEXT_LENGTH

    fun edited(next: CharSequence): GenericSource {
        val commonLength = minOf(text.length, next.length)
        var prefix = 0
        while (prefix < commonLength && text[prefix] == next[prefix]) {
            if (prefix and 1023 == 0) ProgressManager.checkCanceled()
            prefix++
        }
        if (prefix == text.length && prefix == next.length) {
            return this
        }

        var oldEnd = text.length
        var newEnd = next.length
        while (oldEnd > prefix && newEnd > prefix && text[oldEnd - 1] == next[newEnd - 1]) {
            if (oldEnd and 1023 == 0) ProgressManager.checkCanceled()
            oldEnd--
            newEnd--
        }
        return edited(next, SourceEdit(prefix, oldEnd, newEnd))
    }

    fun edited(next: CharSequence, edit: SourceEdit): GenericSource {
        val (from, oldEnd, newEnd) = edit
        val shift = newEnd - oldEnd

        // A recognized semicolon or brace resets SlangLexer state. Its non-whitespace character also
        // stops identifier lookahead, so edits after it cannot affect the tokens before it.
        var startIndex = tokens.lowerBound(from)
        while (startIndex > 0 && !tokens.type(startIndex - 1).isRestartToken()) {
            ProgressManager.checkCanceled()
            startIndex--
        }
        val start = if (startIndex == 0) 0 else tokens.end(startIndex - 1)
        var suffixIndex = tokens.size
        val changed = GenericTokens.lex(next, start) { offset, type ->
            if (offset < newEnd || !type.isRestartToken()) return@lex false

            val oldStart = offset - shift
            val index = tokens.lowerBound(oldStart)
            if (tokens.type(index) !== type || tokens.start(index) != oldStart) return@lex false

            // This delimiter was recognized on both sides, even if the edit affected a preceding literal.
            suffixIndex = index
            true
        }

        var first = startIndex
        var oldLast = suffixIndex
        var newLast = startIndex + changed.size
        while (first < oldLast && first < newLast && tokens.sameSyntax(first, changed, first - startIndex)) {
            ProgressManager.checkCanceled()
            first++
        }
        while (oldLast > first && newLast > first &&
            tokens.sameSyntax(oldLast - 1, changed, newLast - startIndex - 1)) {
            ProgressManager.checkCanceled()
            oldLast--
            newLast--
        }
        val nextTokens = tokens.replace(
            startIndex, suffixIndex, changed, shift, sameSyntax = first == oldLast && first == newLast,
        )
        val updated = context.withChangedTokens(next, nextTokens, first, oldLast, newLast)
        return GenericSource(next, nextTokens, updated)
    }

    private fun IElementType?.isRestartToken(): Boolean =
        this === SlangLexer.SEMICOLON || this === SlangLexer.LBRACE || this === SlangLexer.RBRACE
}

private const val LARGE_TOKEN_COUNT = 64 * 1024
private const val LARGE_TEXT_LENGTH = 512 * 1024
