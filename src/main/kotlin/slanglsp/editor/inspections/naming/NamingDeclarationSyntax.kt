package slanglsp.editor.inspections.naming

import com.intellij.psi.TokenType
import slanglsp.language.DeclarationParameters
import slanglsp.language.SlangLexer
import slanglsp.settings.codestyle.NamingRule.Category

/** slangd may report a provisional declaration while the user is still entering its name. */
internal object NamingDeclarationSyntax {
    private val aggregates = setOf("{", "<", ":", ";")
    private val variables = setOf(";", "=", "[", ":", ",")

    fun isComplete(text: String, end: Int, category: Category): Boolean =
        when (category) {
            Category.TYPES, Category.INTERFACES, Category.ENUMS, Category.NAMESPACES -> nextToken(text, end) in aggregates
            Category.GLOBALS, Category.FIELDS, Category.LOCALS, Category.CONSTANTS -> nextToken(text, end) in variables
            else -> true
        }

    fun hasParameterList(text: String, nameEnd: Int, symbolEnd: Int): Boolean {
        // slangd sometimes reports the final token's start as the end of its symbol.
        val limit = if (text.getOrNull(symbolEnd) == ')') symbolEnd + 1 else symbolEnd
        if (limit <= nameEnd || nextToken(text, nameEnd, limit) !in setOf("(", "<")) {
            return false
        }
        return DeclarationParameters.collect(text, nameEnd, limit) { } != null
    }

    private fun nextToken(text: String, offset: Int, limit: Int = text.length): String? {
        val lexer = SlangLexer()
        lexer.start(text, offset, limit, 0)
        while (true) {
            when (lexer.tokenType) {
                null -> return null
                TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT -> lexer.advance()
                else -> return lexer.tokenText
            }
        }
    }
}
