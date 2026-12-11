package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.Strings

/** Source-only fields of a simple aggregate. An unsupported member makes the entire result uncertain. */
internal class SimpleStructFields(private val lexer: SlangLexer, private val rejectDirectives: Boolean = false) {
    class Field(val type: TextRange, val name: TextRange, val isStatic: Boolean)

    /** Starts on `struct` or `class`. Like [read], leaves the cursor on the declaration's last token. */
    fun readAggregate(allowMethods: Boolean): List<Field>? {
        advance()
        if (lexer.tokenType?.isSlangIdentifierToken() != true) return null

        advance()
        return when (lexer.tokenType) {
            SlangLexer.SEMICOLON -> emptyList()
            SlangLexer.LBRACE -> read(allowSemantics = true, allowMethods = allowMethods)
            else -> null
        }
    }

    /** Starts on the opening brace and, on success, leaves the cursor on the closing brace. */
    fun read(allowSemantics: Boolean = false, allowMethods: Boolean = true): List<Field>? {
        val fields = mutableListOf<Field>()
        advance()
        while (lexer.tokenType !== SlangLexer.RBRACE) {
            var isStatic = false
            while (matchesAny(fieldModifiers)) {
                isStatic = isStatic || at("static")
                advance()
            }
            val first = range() ?: return null
            val firstIsType = isType()
            val firstIsBinding = at("let") || at("var")
            val firstIsFunctionPrefix = firstIsType || at("void") || at("func")
            advance()
            if (lexer.tokenType?.isSlangIdentifierToken() != true) return null
            val name = range() ?: return null
            advance()
            if (lexer.tokenType === SlangLexer.LPAREN) {
                // Ordinary methods aren't fields. Custom constructors and complex signatures need Slang.
                if (!allowMethods || !firstIsFunctionPrefix || !skipGroup("(", ")")) return null
                advance()
                if (lexer.tokenType === SlangLexer.LBRACE && skipGroup("{", "}")) {
                    advance()
                } else if (lexer.tokenType === SlangLexer.SEMICOLON) {
                    advance()
                } else {
                    return null
                }
                continue
            }
            val type = if (firstIsBinding && at(":")) {
                advance()
                if (!isType()) return null
                checkNotNull(range()).also { advance() }
            } else {
                if (!firstIsType) return null
                first
            }
            if (allowSemantics && at(":")) {
                advance()
                if (lexer.tokenType?.isSlangIdentifierToken() != true) return null
                advance()
            }
            if (at("=") && !skipInitializer()) return null
            if (lexer.tokenType !== SlangLexer.SEMICOLON) return null

            fields.add(Field(type, name, isStatic))
            advance()
        }

        return fields
    }

    private fun skipInitializer(): Boolean {
        advance()
        while (lexer.tokenType != null) {
            when {
                lexer.tokenType === SlangLexer.SEMICOLON -> return true
                at("(") -> if (!skipGroup("(", ")")) return false
                at("[") -> if (!skipGroup("[", "]")) return false
                at("{") -> if (!skipGroup("{", "}")) return false
                atDirective() || matchesAny(initializerBoundaries) -> return false
            }
            advance()
        }
        return false
    }

    private fun skipGroup(open: String, close: String): Boolean {
        var depth = 1
        advance()
        while (lexer.tokenType != null) {
            if (atDirective()) return false
            if (at(open)) depth++
            if (at(close) && --depth == 0) return true
            advance()
        }
        return false
    }

    private fun advance() {
        do {
            ProgressManager.checkCanceled()
            lexer.advance()
        } while (lexer.tokenType.isSlangTrivia())
    }

    private fun range(): TextRange? = lexer.tokenType?.let { TextRange(lexer.tokenStart, lexer.tokenEnd) }

    private fun isType(): Boolean =
        lexer.tokenType === SlangLexer.BUILTIN_TYPE || lexer.tokenType?.isSlangIdentifierToken() == true

    private fun atDirective(): Boolean = rejectDirectives && lexer.tokenType === SlangLexer.DIRECTIVE

    private fun matchesAny(words: Array<String>): Boolean = words.any(::at)

    private fun at(word: String): Boolean =
        lexer.tokenType != null && lexer.tokenEnd - lexer.tokenStart == word.length &&
            Strings.startsWith(lexer.bufferSequence, lexer.tokenStart, word)
}

private val fieldModifiers = arrayOf("const", "static", "public", "private", "protected", "internal")
private val initializerBoundaries = arrayOf("}", ")", "]", ",", "<", ">")

internal fun CharSequence.startsSimpleAggregate(start: Int, end: Int): Boolean =
    end - start == 6 && Strings.startsWith(this, start, "struct") ||
        end - start == 5 && Strings.startsWith(this, start, "class")
