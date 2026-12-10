package slanglsp.language

import com.intellij.psi.tree.IElementType

/** Only scan at candidate brackets; keep the color overrides, not a second queue of lexer tokens. */
internal class AttributeLookahead(private val operands: CallableOperandScanner) {
    private val lexer = SlangLexer()
    private var offsets = IntArray(8)
    private var size = 0
    private var next = 0
    private var anchor = -1
    private var through = -1
    private var limit = 0

    fun restart(source: CharSequence, offset: Int, end: Int, distance: Int) {
        anchor = -1
        through = -1
        size = 0
        next = 0
        if (distance in 1..offset) {
            val start = offset - distance
            if (source[start] == '[' && canStart(source, start)) {
                scan(source, start, end)
                return
            }
        }
        lexer.start(source, offset, offset, 0)
    }

    fun color(source: CharSequence, offset: Int, end: Int, type: IElementType?): IElementType? {
        if (type === SlangLexer.LBRACKET && offset >= through && canStart(source, offset)) {
            scan(source, offset, end)
        }
        while (next < size) {
            val entry = offsets[next]
            val at = if (entry < 0) entry.inv() else entry
            if (at > offset) break
            next++
            if (at == offset) return if (entry < 0) SlangLexer.FUNCTION else SlangLexer.TYPE
        }
        return type
    }

    // A nonzero state anchors editor restarts before the speculative group, including its trailing context.
    fun distance(offset: Int): Int = if (offset <= through) offset - anchor else 0

    private fun scan(source: CharSequence, offset: Int, end: Int) {
        anchor = offset
        limit = offset + minOf(end - offset, MAX_LOOKAHEAD)
        size = 0
        next = 0
        lexer.start(source, offset, end, 0)
        if (!readGroup()) size = 0
        through = if (lexer.tokenType == null) limit else minOf(lexer.tokenStart, limit)
    }

    private fun readGroup(): Boolean {
        do {
            consume()
            val doubled = at('[')
            if (doubled) consume()
            if (!readAttribute()) return lexer.tokenType == null
            while (at(',')) {
                consume()
                if (!readAttribute()) return lexer.tokenType == null
            }
            if (!at(']')) return lexer.tokenType == null
            consume()
            if (doubled) {
                if (!at(']')) return lexer.tokenType == null
                consume()
            }
        } while (at('['))
        // A line-leading subscript can look like an attribute up to the closing bracket.
        return lexer.tokenType == null || startsName()
    }

    private fun readAttribute(): Boolean {
        if (!startsName()) return false

        var nameStart = lexer.tokenStart
        var nameEnd = lexer.tokenEnd
        consume()
        val source = lexer.bufferSequence
        while (at(':') && source.getOrNull(lexer.tokenEnd) == ':') {
            consume()
            consume()
            if (!startsName()) return false
            nameStart = lexer.tokenStart
            nameEnd = lexer.tokenEnd
            consume()
        }
        add(nameStart)
        if (!at('(')) return true

        val operand = if (matchesName(source, nameStart, nameEnd, callableAttributes)) {
            operands.findStart(source, lexer.tokenEnd, lexer.bufferEnd)
        } else {
            -1
        }
        var depth = 1
        consume()
        while (depth > 0) {
            if (lexer.tokenType == null || lexer.tokenStart >= limit) return false
            if (lexer.tokenStart == operand) add(lexer.tokenStart.inv())
            if (at('(')) depth++
            if (at(')')) depth--
            consume()
        }
        return true
    }

    private fun add(offset: Int) {
        if (size == offsets.size) offsets = offsets.copyOf(size * 2)
        offsets[size++] = offset
    }

    private fun at(char: Char): Boolean =
        lexer.tokenType != null && lexer.tokenStart < limit &&
            lexer.tokenEnd - lexer.tokenStart == 1 && lexer.bufferSequence[lexer.tokenStart] == char

    private fun startsName(): Boolean {
        val start = lexer.tokenStart
        if (lexer.tokenType == null || start >= limit) return false
        val source = lexer.bufferSequence
        if (!source[start].isIdentifierLetter()) return false
        for (index in start + 1 until lexer.tokenEnd) {
            val char = source[index]
            if (!char.isIdentifierLetter() && char !in '0'..'9') return false
        }
        return true
    }

    private fun consume() {
        lexer.advance()
        while (lexer.tokenStart < limit && lexer.tokenType.isSlangTrivia()) {
            lexer.advance()
        }
    }

    private fun canStart(source: CharSequence, start: Int): Boolean {
        var index = start - 1
        while (index >= 0) {
            val char = source[index]
            if (char == '\n' || char == '\r' || char == ';' || char == '{' || char == '}') return true
            if (!char.isWhitespace()) return false
            index--
        }
        return true
    }

    private fun Char.isIdentifierLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this == '_'

    private companion object {
        const val MAX_LOOKAHEAD = 1024
    }
}

private val callableAttributes = arrayOf(
    "ForwardDerivative", "ForwardDerivativeOf", "BackwardDerivative", "BackwardDerivativeOf",
    "PrimalSubstitute", "PrimalSubstituteOf",
)
