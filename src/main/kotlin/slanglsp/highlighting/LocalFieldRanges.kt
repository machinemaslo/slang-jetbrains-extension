package slanglsp.highlighting

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.Strings
import slanglsp.language.SimpleStructFields
import slanglsp.language.SlangLexer
import slanglsp.language.afterPreprocessorDirective
import slanglsp.language.isSlangIdentifierToken
import slanglsp.language.isSlangTrivia

/** A null result means declaration colors need the server's view of this file. */
internal fun localFieldRanges(text: CharSequence): List<TextRange>? {
    val lexer = SlangLexer().apply { start(text) }
    val members = SimpleStructFields(lexer, rejectDirectives = true)
    val fields = mutableListOf<TextRange>()
    while (lexer.tokenType != null) {
        ProgressManager.checkCanceled()
        val start = lexer.tokenStart
        val length = lexer.tokenEnd - start
        when (text[start]) {
            '#' -> if (lexer.tokenType === SlangLexer.DIRECTIVE) {
                val directive = lexer.tokenText.drop(1).trimStart()
                // These don't introduce or remove declarations. Macros, includes and conditional branches can.
                if (directive != "warning" && directive != "error") return null
                lexer.start(text, afterPreprocessorDirective(text, lexer.tokenEnd), text.length, 0)
                continue
            }
            's', 'c' -> {
                val simpleAggregate = length == 6 && Strings.startsWith(text, start, "struct") ||
                    length == 5 && Strings.startsWith(text, start, "class")
                if (simpleAggregate && lexer.tokenType === SlangLexer.KEYWORD) {
                    lexer.nextCodeToken()
                    if (lexer.tokenType?.isSlangIdentifierToken() != true) return null
                    lexer.nextCodeToken()
                    when (lexer.tokenType) {
                        SlangLexer.SEMICOLON -> Unit // Forward declaration.
                        SlangLexer.LBRACE -> {
                            val parsed = members.read(allowSemantics = true, allowMethods = false) ?: return null
                            // The server can distinguish aggregate variables from instance fields.
                            if (parsed.any { it.isStatic }) return null
                            parsed.mapTo(fields, SimpleStructFields.Field::name)
                        }
                        else -> return null
                    }
                } else if (length == 7 && Strings.startsWith(text, start, "cbuffer")) return null
            }
            't' -> if (length == 7 && Strings.startsWith(text, start, "tbuffer")) return null
            'e' -> if (length == 9 && Strings.startsWith(text, start, "extension") ||
                length == 4 && Strings.startsWith(text, start, "enum")
            ) return null
            'i' -> if (length == 9 && Strings.startsWith(text, start, "interface")) return null
        }
        lexer.advance()
    }
    return fields
}

private fun SlangLexer.nextCodeToken() {
    do {
        ProgressManager.checkCanceled()
        advance()
    } while (tokenType.isSlangTrivia())
}
