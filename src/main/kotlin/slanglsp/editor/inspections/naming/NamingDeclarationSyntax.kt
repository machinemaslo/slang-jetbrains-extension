package slanglsp.editor.inspections.naming

import com.intellij.psi.TokenType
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

    private fun nextToken(text: String, offset: Int): String? {
        val lexer = SlangLexer()
        lexer.start(text, offset, text.length, 0)
        while (true) {
            when (lexer.tokenType) {
                null -> return null
                TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT -> lexer.advance()
                else -> return lexer.tokenText
            }
        }
    }
}
