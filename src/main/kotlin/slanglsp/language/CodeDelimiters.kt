package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.tree.IElementType

internal fun IElementType.isOpeningDelimiter(): Boolean =
    this === SlangLexer.LPAREN || this === SlangLexer.LBRACKET || this === SlangLexer.LBRACE

internal fun IElementType.matchingOpener(): IElementType? = when (this) {
    SlangLexer.RPAREN -> SlangLexer.LPAREN
    SlangLexer.RBRACKET -> SlangLexer.LBRACKET
    SlangLexer.RBRACE -> SlangLexer.LBRACE
    else -> null
}

/** Pairs the unambiguous groups in a token stream. Callers choose which syntax interrupts a group. */
internal class DelimiterPairs(
    size: Int,
    typeAt: (Int) -> IElementType,
    breaksGroup: (Int) -> Boolean = { false },
) {
    private val closers = IntArray(size) { -1 }
    private val openers = IntArray(size) { -1 }

    init {
        val opened = ArrayDeque<Int>()
        for (index in 0 until size) {
            ProgressManager.checkCanceled()
            if (breaksGroup(index)) {
                opened.clear()
                continue
            }
            val type = typeAt(index)
            if (type.isOpeningDelimiter()) {
                opened.addLast(index)
                continue
            }
            val opener = type.matchingOpener() ?: continue
            val start = opened.removeLastOrNull() ?: continue
            if (typeAt(start) === opener) {
                closers[start] = index
                openers[index] = start
            } else {
                opened.clear()
            }
        }
    }

    fun closing(open: Int): Int? = closers[open].takeIf { it >= 0 }

    fun opening(close: Int): Int? = openers[close].takeIf { it >= 0 }
}
