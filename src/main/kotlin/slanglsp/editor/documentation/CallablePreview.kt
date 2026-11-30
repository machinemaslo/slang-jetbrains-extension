package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import slanglsp.language.SlangLexer

/** Finds the argument list for the IDE's compact Parameter Info presentation. */
internal object CallablePreview {
    fun parameters(signature: String): TextRange? {
        val lexer = SlangLexer()
        lexer.start(signature)
        var genericDepth = 0
        var depth = 0
        var opening = -1
        while (lexer.tokenType != null) {
            when (lexer.tokenText) {
                "<" -> if (opening < 0) genericDepth++
                ">" -> if (opening < 0 && genericDepth > 0) genericDepth--
                "(" -> if (genericDepth == 0) {
                    if (opening < 0) {
                        opening = lexer.tokenStart
                    }
                    depth++
                }
                ")" -> if (opening >= 0 && --depth == 0) {
                    return TextRange(opening, lexer.tokenEnd)
                }
            }
            lexer.advance()
        }
        return null
    }
}
