package slanglsp.language

import com.intellij.psi.tree.IElementType

/** Reuses the source declaration scan to color fields on the editor's first syntax pass. */
internal class FieldLookahead {
    private val lexer = SlangLexer()
    private val members = SimpleStructFields(lexer, rejectDirectives = true)
    private var fieldStarts = emptySet<Int>()
    private var anchor = -1
    private var through = -1

    fun restart(source: CharSequence, offset: Int, end: Int, distance: Int) {
        fieldStarts = emptySet()
        anchor = -1
        through = -1
        if (distance in 1..offset) {
            scan(source, offset - distance, end)
        }
    }

    fun color(source: CharSequence, start: Int, tokenEnd: Int, end: Int, type: IElementType?): IElementType? {
        if (start >= through && type === SlangLexer.KEYWORD && source.startsSimpleAggregate(start, tokenEnd)) {
            scan(source, start, end)
        }
        return if (start in fieldStarts) SlangLexer.FIELD else type
    }

    // Keep incremental restarts anchored before the declaration, including unsuccessful lookahead.
    fun distance(offset: Int): Int = if (offset <= through) offset - anchor else 0

    private fun scan(source: CharSequence, start: Int, end: Int) {
        anchor = start
        val limit = start + minOf(end - start, MAX_LOOKAHEAD)
        lexer.start(source, start, limit, 0)
        val parsed = if (lexer.tokenType === SlangLexer.KEYWORD && source.startsSimpleAggregate(start, lexer.tokenEnd)) {
            members.readAggregate(allowMethods = true)
        } else {
            null
        }
        fieldStarts = parsed?.mapNotNullTo(hashSetOf()) { field ->
            field.name.startOffset.takeUnless { field.isStatic }
        } ?: emptySet()
        through = if (lexer.tokenType == null) limit else lexer.tokenEnd
    }

    private companion object {
        const val MAX_LOOKAHEAD = 1023 // The lexer state reserves ten bits for this distance.
    }
}
