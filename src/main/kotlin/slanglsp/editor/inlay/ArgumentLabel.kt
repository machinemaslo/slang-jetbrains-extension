package slanglsp.editor.inlay

import com.intellij.psi.TokenType
import slanglsp.language.SlangLexer

private val vector = Regex("""vector<(\w+),\s*([1-4])>""")
private val matrix = Regex("""matrix<(\w+),\s*([1-4]),\s*([1-4])>""")

private fun matchesConstructor(name: String, label: String?): Boolean {
    val type = label?.trim()?.removePrefix(":")?.trimStart() ?: return false
    if (name == type) return true
    // slangd expands a source constructor such as float4 to vector<float,4>.
    val shape = vector.matchEntire(type) ?: matrix.matchEntire(type) ?: return false
    return name == shape.groupValues[1] + shape.groupValues.drop(2).joinToString("x")
}

/** A literal or matching constructor must be the entire initializer. */
internal fun obviousInitializer(source: CharSequence, offset: Int, label: String?): Boolean {
    if (offset !in source.indices) return false
    val lexer = SlangLexer()
    lexer.start(source, offset, source.length, 0)
    fun advance() {
        lexer.advance()
        skipTrivia(lexer)
    }
    skipTrivia(lexer)
    if (lexer.tokenType == null || lexer.tokenText != "=") return false
    advance()
    if (lexer.tokenType == null) return false
    if (lexer.tokenText == "+" || lexer.tokenText == "-") advance()
    if (lexer.tokenType == null) return false
    when {
        lexer.tokenType == SlangLexer.NUMBER || lexer.tokenType == SlangLexer.STRING ||
            lexer.tokenText == "true" || lexer.tokenText == "false" -> advance()
        matchesConstructor(lexer.tokenText, label) -> {
            advance()
            if (lexer.tokenType == null || lexer.tokenText != "(") return false
            var depth = 0
            var budget = 512
            do {
                if (lexer.tokenType == null || --budget == 0) return false
                when (lexer.tokenText) {
                    "(" -> depth++
                    ")" -> depth--
                    ";" -> return false
                }
                advance()
            } while (depth > 0)
        }
        else -> return false
    }
    return lexer.tokenType != null && lexer.tokenText == ";"
}

/** Keep a name hint only when a positional value needs a label. */
internal fun shouldLabelArgument(text: CharSequence, offset: Int, name: String?, checkSetter: Boolean = false): Boolean {
    val lexer = SlangLexer()
    lexer.start(text, offset.coerceIn(0, text.length), text.length, 0)
    skipTrivia(lexer)
    if (lexer.tokenType == null || lexer.tokenText in terminators) {
        return false
    }
    if (name == null) {
        return true
    }

    val start = lexer.tokenStart
    if (hasNameComment(text, start, name)) {
        return false
    }
    if (lexer.tokenText == name) {
        lexer.advance()
        skipTrivia(lexer)
        if (lexer.tokenType == null || lexer.tokenText in terminators) {
            return false
        }
        lexer.start(text, start, text.length, 0)
    }
    return !checkSetter || !isSetterArgument(text, lexer, name)
}

private fun hasNameComment(text: CharSequence, start: Int, name: String): Boolean {
    val end = skipWhitespaceBack(text, start)
    if (end < 4 || !text.startsWith("*/", end - 2)) {
        return false
    }
    val opening = text.lastIndexOf("/*", end - 4)
    return opening >= 0 && text.subSequence(opening + 2, end - 2).trim {
        it.isWhitespace() || it in ".=:"
    }.toString() == name
}

private fun isSetterArgument(text: CharSequence, lexer: SlangLexer, name: String): Boolean {
    val opening = skipWhitespaceBack(text, lexer.tokenStart) - 1
    if (opening < 0 || text[opening] != '(') {
        return false
    }
    val end = skipWhitespaceBack(text, opening)
    var start = end
    while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')) {
        start--
    }
    val callee = text.subSequence(start, end).toString()
    if (!callee.startsWith("set", ignoreCase = true) || !callee.drop(3).trimStart('_').equals(name, ignoreCase = true)) {
        return false
    }
    val closers = ArrayDeque<String>()
    repeat(512) {
        if (lexer.tokenType == null) {
            return false
        }
        when (val token = lexer.tokenText) {
            "(" -> closers.addLast(")")
            "[" -> closers.addLast("]")
            "{" -> closers.addLast("}")
            ")", "]", "}" -> {
                if (closers.isEmpty()) {
                    return token == ")"
                }
                if (closers.removeLast() != token) {
                    return false
                }
            }
            "," -> if (closers.isEmpty()) return false
            ";" -> return false
        }
        lexer.advance()
    }
    return false
}

private fun skipTrivia(lexer: SlangLexer) {
    while (lexer.tokenType in trivia) {
        lexer.advance()
    }
}

private fun skipWhitespaceBack(text: CharSequence, offset: Int): Int {
    var end = offset
    while (end > 0 && text[end - 1].isWhitespace()) {
        end--
    }
    return end
}

private val trivia = setOf(TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT)
private val terminators = setOf(")", "}", ",", ";")
