package slanglsp.language

import com.intellij.openapi.util.TextRange
import com.intellij.psi.TokenType

/** Only simple, syntactically unambiguous named parameters are supplemented locally. */
internal object DeclarationParameters {
    data class Parameter(val name: String, val range: TextRange, val generic: Boolean, val input: Boolean = false)

    /** Returns the end of the ordinary parameter list when it is complete. */
    fun collect(
        text: CharSequence,
        start: Int,
        end: Int,
        namedSyntax: Boolean = false,
        accept: (Parameter) -> Unit,
    ): Int? {
        val lexer = SlangLexer()
        lexer.start(text, start, end, 0)
        val segment: MutableList<Token> = ArrayList()
        var depth = 0
        var angles = 0
        var started = false
        var generic = false
        while (lexer.tokenType != null) {
            val type = lexer.tokenType
            val token = lexer.tokenText
            if (type === TokenType.WHITE_SPACE || type === SlangLexer.COMMENT || type === SlangLexer.BLOCK_COMMENT) {
                lexer.advance()
                continue
            }
            if (!started) {
                if (token == "<" && !generic) {
                    generic = true
                    angles = 1
                    lexer.advance()
                    continue
                }
                if (generic) {
                    if (token == ">" && angles == 1) {
                        addGeneric(segment, accept)
                        segment.clear()
                        generic = false
                        angles = 0
                    } else if (token == "," && angles == 1) {
                        addGeneric(segment, accept)
                        segment.clear()
                    } else {
                        segment.add(Token(token, lexer.tokenStart, token.matches("[A-Za-z_][A-Za-z_0-9]*".toRegex())))
                        if (token == "<") {
                            angles++
                        } else if (token == ">") {
                            angles--
                        }
                    }
                    lexer.advance()
                    continue
                }
                if (token != "(") {
                    return null
                }
                started = true
                depth = 1
            } else if (token == ")" && depth == 1) {
                add(segment, namedSyntax, accept)
                return lexer.tokenEnd
            } else if (token == "," && depth == 1 && angles == 0) {
                add(segment, namedSyntax, accept)
                segment.clear()
            } else {
                segment.add(Token(token, lexer.tokenStart, token.matches("[A-Za-z_][A-Za-z_0-9]*".toRegex())))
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
            lexer.advance()
        }
        return null
    }

    private fun addGeneric(tokens: List<Token>, accept: (Parameter) -> Unit) {
        if (tokens.isEmpty()) {
            return
        }
        val index = if (tokens.first().text in setOf("let", "typename", "class")) 1 else 0
        if (index >= tokens.size) {
            return
        }
        val name = tokens[index]
        if (name.identifier &&
            (index + 1 == tokens.size || mutableSetOf<String?>(":", "=").contains(tokens[index + 1].text))) {
            accept(Parameter(name.text, TextRange.from(name.offset, name.text.length), generic = true))
        }
    }

    private fun add(tokens: List<Token>, namedSyntax: Boolean, accept: (Parameter) -> Unit) {
        if (namedSyntax) {
            val name = tokens.firstOrNull() ?: return
            if (tokens.size >= 3 && name.identifier && tokens[1].text == ":") {
                val input = tokens.drop(2).takeWhile { it.text != "=" }.none { it.text in MUTABLE_PARAMETER_MODIFIERS }
                accept(Parameter(name.text, TextRange.from(name.offset, name.text.length), generic = false, input = input))
            }
            return
        }
        var end = tokens.size
        run {
            var i = 0
            while (i < end) {
                if (mutableSetOf<String?>(":", "=", "[").contains(tokens[i].text)) {
                    end = i
                    break
                }
                i++
            }
        }
        if (end < 2) {
            return
        }
        val modifiers: MutableSet<String> =
            mutableSetOf("in", "out", "inout", "const", "uniform", "no_diff", "ref", "constref")
        var hasType = false
        for (i in 0..<end - 1) {
            if (!modifiers.contains(tokens[i].text)) {
                hasType = true
                break
            }
        }
        if (!hasType) {
            return
        }
        val name = tokens[end - 1]
        val before = tokens[end - 2]
        if (name.identifier &&
            (before.identifier ||
                before.text in setOf(">", "*", "&") ||
                before.text.matches("(bool|int|uint|float|double|half)[0-9x]*".toRegex()))) {
            val input = tokens.take(end).none { it.text in MUTABLE_PARAMETER_MODIFIERS }
            accept(Parameter(name.text, TextRange.from(name.offset, name.text.length), generic = false, input = input))
        }
    }

    private val MUTABLE_PARAMETER_MODIFIERS = setOf("out", "inout", "ref")

    @JvmRecord private data class Token(val text: String, val offset: Int, val identifier: Boolean)
}
