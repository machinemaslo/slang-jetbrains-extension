package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.TokenType

/** Only simple, syntactically unambiguous named parameters are supplemented locally. */
internal object DeclarationParameters {
    fun usesNamedSyntax(text: CharSequence, nameStart: Int): Boolean {
        var end = nameStart
        while (end > 0 && text[end - 1].isWhitespace()) end--
        val start = end - 4
        return start >= 0 && text.startsWith("func", start) &&
            (start == 0 || !text[start - 1].isLetterOrDigit() && text[start - 1] != '_')
    }

    data class Parameter(val name: String, val range: TextRange, val generic: Boolean, val input: Boolean = false)
    data class Syntax(val parameters: List<Parameter>, val inputs: List<Parameter>, val close: Int?)

    fun syntax(
        text: CharSequence,
        start: Int,
        end: Int,
        namingEnd: Int = end,
        namedSyntax: Boolean = false,
    ): Syntax {
        val lexer = SlangLexer()
        lexer.start(text, start, end.coerceAtLeast(start), 0)
        return syntax(namingEnd, namedSyntax) {
            while (lexer.tokenType in TRIVIA) {
                ProgressManager.checkCanceled()
                lexer.advance()
            }
            ProgressManager.checkCanceled()
            lexer.tokenType?.let { type ->
                CodeToken(lexer.tokenText, lexer.tokenStart, type).also { lexer.advance() }
            }
        }
    }

    fun syntax(tokens: List<CodeToken>, namingEnd: Int, namedSyntax: Boolean): Syntax {
        val iterator = tokens.iterator()
        return syntax(namingEnd, namedSyntax) { if (iterator.hasNext()) iterator.next() else null }
    }

    private inline fun syntax(namingEnd: Int, namedSyntax: Boolean, next: () -> CodeToken?): Syntax {
        val parameters = mutableListOf<Parameter>()
        val inputs = mutableListOf<Parameter>()
        val close = scan(next) { segment, generic, delimiter ->
            val parameter = when {
                generic -> genericParameter(segment)
                namedSyntax -> namedParameter(segment)
                else -> traditionalParameter(segment)
            }
            // Naming keeps the reported range, even if a delimiter just beyond it proved completeness.
            if (parameter != null && delimiter.start < namingEnd) {
                parameters.add(parameter)
            }
            if (!generic && parameter?.input == true) {
                inputs.add(parameter)
            }
        }
        return Syntax(parameters, inputs, close)
    }

    /** Returns the end of the ordinary parameter list when it is complete. */
    private inline fun scan(
        next: () -> CodeToken?,
        accept: (segment: List<CodeToken>, generic: Boolean, delimiter: CodeToken) -> Unit,
    ): Int? {
        val segment = ArrayList<CodeToken>()
        var depth = 0
        var angles = 0
        var started = false
        var generic = false
        while (true) {
            val current = next() ?: return null
            val token = current.text
            if (!started) {
                if (token == "<" && !generic) {
                    generic = true
                    angles = 1
                    continue
                }
                if (generic) {
                    if (token == ">" && angles == 1) {
                        accept(segment, true, current)
                        segment.clear()
                        generic = false
                        angles = 0
                    } else if (token == "," && angles == 1) {
                        accept(segment, true, current)
                        segment.clear()
                    } else {
                        segment.add(current)
                        if (token == "<") {
                            angles++
                        } else if (token == ">") {
                            angles--
                        }
                    }
                    continue
                }
                if (token != "(") {
                    return null
                }
                started = true
                depth = 1
            } else if (token == ")" && depth == 1) {
                accept(segment, false, current)
                return current.end
            } else if (token == "," && depth == 1 && angles == 0) {
                accept(segment, false, current)
                segment.clear()
            } else {
                segment.add(current)
                when (token) {
                    "(",
                    "[" -> depth++
                    ")",
                    "]" -> depth--
                    "<" -> angles++
                    ">" -> angles--
                    else -> {}
                }
            }
        }
    }

    private fun genericParameter(tokens: List<CodeToken>): Parameter? {
        if (tokens.isEmpty()) {
            return null
        }
        val index = if (tokens.first().text in GENERIC_MODIFIERS) 1 else 0
        val name = tokens.getOrNull(index) ?: return null
        if (name.identifier &&
            (index + 1 == tokens.size || tokens[index + 1].text in GENERIC_SUFFIXES)) {
            return Parameter(name.text, TextRange.from(name.start, name.text.length), generic = true)
        }
        return null
    }

    private fun namedParameter(tokens: List<CodeToken>): Parameter? {
        val name = tokens.firstOrNull() ?: return null
        if (tokens.size < 3 || !name.identifier || tokens[1].text != ":") {
            return null
        }
        val input = tokens.asSequence().drop(2).takeWhile { it.text != "=" }.none { it.text in MUTABLE_PARAMETER_MODIFIERS }
        return Parameter(name.text, TextRange.from(name.start, name.text.length), generic = false, input = input)
    }

    private fun traditionalParameter(tokens: List<CodeToken>): Parameter? {
        val end = tokens.indexOfFirst { it.text in PARAMETER_SUFFIXES }.takeIf { it >= 0 } ?: tokens.size
        if (end < 2 || (0..<end - 1).all { tokens[it].text in PARAMETER_MODIFIERS }) {
            return null
        }
        val name = tokens[end - 1]
        val before = tokens[end - 2]
        if (!name.identifier || (!before.identifier && before.text !in TYPE_SUFFIXES)) {
            return null
        }
        val input = (0 until end).none { tokens[it].text in MUTABLE_PARAMETER_MODIFIERS }
        return Parameter(name.text, TextRange.from(name.start, name.text.length), generic = false, input = input)
    }

    private val GENERIC_MODIFIERS = setOf("let", "typename", "class")
    private val GENERIC_SUFFIXES = setOf(":", "=")
    private val PARAMETER_SUFFIXES = setOf(":", "=", "[")
    private val TYPE_SUFFIXES = setOf(">", "*", "&")
    private val PARAMETER_MODIFIERS = setOf("in", "out", "inout", "const", "uniform", "no_diff", "ref", "constref")
    private val MUTABLE_PARAMETER_MODIFIERS = setOf("out", "inout", "ref")
    private val TRIVIA = setOf(TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT)
    private val CodeToken.identifier: Boolean get() = text.isAsciiIdentifier()
}
