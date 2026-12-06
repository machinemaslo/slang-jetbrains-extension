package slanglsp.language

import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

internal class SlangLexerTest {
    @Test
    fun distinguishesKeywordsFromIdentifiersWithTheSameHash() {
        val identifier = "gVnc"
        Assertions.assertEquals("func".hashCode(), identifier.hashCode())

        val tokens = sourceTokens("func $identifier() {}").take(2).toList()
        Assertions.assertEquals(listOf("func", identifier), tokens.map(CodeToken::text))
        Assertions.assertSame(SlangLexer.KEYWORD, tokens[0].type)
        Assertions.assertSame(SlangLexer.FUNCTION, tokens[1].type)
    }

    @Test
    fun numericLiteralsDoNotBecomeIdentifiersOrSwallowOperators() {
        val code = "0xFFu 0X1.Ap-2f 0b101u 0755 1e-3 0E+2 .5h 1.0f 42UL 1. 1+2 3-4 0.x 1..2"
        val numbers = ArrayList<String?>()
        val identifiers = ArrayList<String?>()
        val lexer = SlangLexer()
        lexer.start(code)

        while (lexer.tokenType != null) {
            val token = code.substring(lexer.tokenStart, lexer.tokenEnd)

            if (lexer.tokenType === SlangLexer.NUMBER) {
                numbers.add(token)
            }

            if (lexer.tokenType === SlangLexer.VARIABLE) {
                identifiers.add(token)
            }
            lexer.advance()
        }
        Assertions.assertEquals(
            mutableListOf<String?>(
                "0xFFu",
                "0X1.Ap-2f",
                "0b101u",
                "0755",
                "1e-3",
                "0E+2",
                ".5h",
                "1.0f",
                "42UL",
                "1.",
                "1",
                "2",
                "3",
                "4",
                "0",
                "1",
                "2"),
            numbers)
        Assertions.assertEquals(mutableListOf<String?>("x"), identifiers)
    }

    @Test
    fun restartingLexerAtEveryTokenPreservesDottedImports() {
        val code = "import /* comment */ shared.scene;\nmodule other.module;\nimplementing // comment\n float4.x;\nitem.value;"
        val lexer = SlangLexer()
        lexer.start(code)

        while (lexer.tokenType != null) {
            val restarted = SlangLexer()
            restarted.start(code, lexer.tokenStart, code.length, lexer.state)
            Assertions.assertSame(lexer.tokenType, restarted.tokenType)
            Assertions.assertEquals(lexer.tokenEnd, restarted.tokenEnd)
            lexer.advance()
        }
    }

    @Test
    fun builtinTypeSuffixesKeepTheirExactSpellingRules() {
        val original = Regex("(int|float|uint|bool|half|double)[1-4]?(x[1-4])?")
        val suffixes = listOf("", "0", "1", "4", "5", "x", "x1", "x4", "x5", "1x1", "4x4", "44", "4x4Extra", "_")
        for (base in listOf("int", "float", "uint", "bool", "half", "double", "Float", "integer", "doub", "é")) {
            for (suffix in suffixes) {
                val type = base + suffix
                val lexer = SlangLexer()
                lexer.start("prefix:$type;", "prefix:".length, "prefix:$type".length, 0)
                Assertions.assertEquals(original.matches(type), lexer.tokenType === SlangLexer.BUILTIN_TYPE, type)
            }
        }
    }
}
