package slanglsp.highlighting

import com.intellij.psi.TokenType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.language.SlangLexer

internal class SlangSyntaxHighlighterTest {
    @Test
    fun colorsModernSlangKeywordsWithoutColoringLookalikeIdentifiers() {
        val source = "__include library; func name(f: functype() -> float) { let value = f(); var funcValue = value; }"
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        lexer.start(source)
        val keywords = buildList {
            while (true) {
                val token = lexer.tokenType ?: break
                if (SyntaxColors.KEYWORD in SlangSyntaxHighlighter.getTokenHighlights(token)) {
                    add(source.substring(lexer.tokenStart, lexer.tokenEnd))
                }
                lexer.advance()
            }
        }
        assertEquals(listOf("__include", "func", "functype", "let", "var"), keywords)
    }

    @Test
    fun colorsKnownCallableOperandsBeforeSemanticHighlighting() {
        val source = """
            fwd_diff(squaredLength)(input);
            bwd_diff(Math::Functions<float>.square)(input, resultGradient);
            __fwd_diff(fwd_diff(/* nested */ power<float>))(input);
            __bwd_diff(square)(input, resultGradient);
            __func_extension __apply(calculate)(input);
            __func_as_type(square);
            __dispatch_kernel(kernel, dispatchSize, groupSize);
            [ForwardDerivativeOf(square)]
            [BackwardDerivative(Math::backward)]
            [PrimalSubstituteOf(square)]
            twice(square, x);
            __helper(x);
        """.trimIndent()
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        lexer.start(source)
        val functions = mutableListOf<String>()
        val keywords = mutableListOf<String>()
        while (true) {
            val token = lexer.tokenType ?: break
            val spelling = source.substring(lexer.tokenStart, lexer.tokenEnd)
            when (SlangSyntaxHighlighter.getTokenHighlights(token).singleOrNull()) {
                SyntaxColors.FUNCTION -> functions.add(spelling)
                SyntaxColors.KEYWORD -> keywords.add(spelling)
            }
            lexer.advance()
        }
        assertEquals(
            listOf(
                "squaredLength", "square", "power", "square", "calculate", "square",
                "kernel", "square", "backward", "square", "twice", "__helper",
            ),
            functions,
        )
        assertEquals(
            listOf(
                "fwd_diff", "bwd_diff", "__fwd_diff", "fwd_diff", "__bwd_diff",
                "__func_extension", "__apply", "__func_as_type", "__dispatch_kernel",
            ),
            keywords,
        )
    }

    @Test
    fun colorsAttributesBeforeSemanticHighlightingWithoutColoringSubscriptsAsAttributes() {
        val source = """
            [[vk::binding(0, 0)]] RWStructuredBuffer<uint> output;
            [shader("compute")]
            [numthreads(64, 1, 1), WaveSize(32)]
            void writeSample()
            {
                output[shader(0)] = output
                    [numthreads(1)];
            }
        """.trimIndent()
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        lexer.start(source)
        val names = mutableListOf<String>()
        val calls = mutableListOf<String>()
        while (true) {
            val token = lexer.tokenType ?: break
            val spelling = source.substring(lexer.tokenStart, lexer.tokenEnd)
            when (SlangSyntaxHighlighter.getTokenHighlights(token).singleOrNull()) {
                SyntaxColors.TYPE_NAME -> names.add(spelling)
                SyntaxColors.FUNCTION -> calls.add(spelling)
            }
            lexer.advance()
        }
        assertEquals(listOf("binding", "RWStructuredBuffer", "uint", "shader", "numthreads", "WaveSize"), names)
        assertEquals(listOf("writeSample", "shader", "numthreads"), calls)
    }

    @Test
    fun restoresAttributeAndCallableColorsAtLexerRestartPoints() {
        val source = """
            [[vk::binding(0, 0)]]
            [ForwardDerivativeOf(Math::square<float>), WaveSize(32)]
            float evaluate(float x) { return fwd_diff(square)(x); }
            [PrimalSubstituteOf(replacement)]
        """.trimIndent()
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        val restarted = SlangSyntaxHighlighter.highlightingLexer
        lexer.start(source)
        while (lexer.tokenType != null) {
            restarted.start(source, lexer.tokenStart, source.length, lexer.state)
            assertEquals(lexer.tokenType, restarted.tokenType, "Restart at ${lexer.tokenStart}")
            assertEquals(lexer.tokenEnd, restarted.tokenEnd)
            lexer.advance()
        }
    }

    @Test
    fun colorsStructFieldsBeforeSemanticHighlightingAndAcrossRestarts() {
        val source = """
            struct Forward;
            struct Material {
                float roughness : TEXCOORD0;
                var metallic : float = 0.5;
                static float sharedValue;
                float evaluate() { float roughness = 0; return roughness; }
            };
            float outside;
        """.trimIndent()
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        val restarted = SlangSyntaxHighlighter.highlightingLexer
        val fields = mutableListOf<String>()
        lexer.start(source)
        while (true) {
            val token = lexer.tokenType ?: break
            restarted.start(source, lexer.tokenStart, source.length, lexer.state)
            assertEquals(token, restarted.tokenType, "Restart at ${lexer.tokenStart}")
            if (SyntaxColors.FIELD in SlangSyntaxHighlighter.getTokenHighlights(token)) {
                fields.add(source.substring(lexer.tokenStart, lexer.tokenEnd))
            }
            lexer.advance()
        }
        assertEquals(listOf("roughness", "metallic"), fields)
    }

    @Test
    fun colorsMemberAccessBeforeSemanticHighlightingAndAcrossRestarts() {
        val source = """
            import example.materials;
            float getRoughness(PlaygroundMaterial value) {
                return value.roughness + value . /* member */ Roughness;
            }
            value.evaluate();
            value.evaluate /* call */ (1);
            value.evaluate<float>(1);
            let range = 1..limit;
        """.trimIndent()
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        val restarted = SlangSyntaxHighlighter.highlightingLexer
        val fields = mutableListOf<String>()
        val calls = mutableListOf<String>()
        lexer.start(source)
        while (true) {
            val token = lexer.tokenType ?: break
            restarted.start(source, lexer.tokenStart, source.length, lexer.state)
            assertEquals(token, restarted.tokenType, "Restart at ${lexer.tokenStart}")
            val spelling = source.substring(lexer.tokenStart, lexer.tokenEnd)
            when (SlangSyntaxHighlighter.getTokenHighlights(token).singleOrNull()) {
                SyntaxColors.FIELD -> fields.add(spelling)
                SyntaxColors.FUNCTION -> calls.add(spelling)
            }
            lexer.advance()
        }

        assertEquals(listOf("roughness", "Roughness"), fields)
        assertEquals(listOf("getRoughness", "evaluate", "evaluate", "evaluate"), calls)
    }

    @Test
    fun reusesHighlightArraysForTokensWithTheSameColor() {
        val type = SlangSyntaxHighlighter.getTokenHighlights(SlangLexer.TYPE)
        val brace = SlangSyntaxHighlighter.getTokenHighlights(SlangLexer.LBRACE)

        assertEquals(SyntaxColors.TYPE_NAME, type.single())
        assertSame(type, SlangSyntaxHighlighter.getTokenHighlights(SlangLexer.BUILTIN_TYPE))
        assertEquals(SyntaxColors.BRACES, brace.single())
        assertSame(brace, SlangSyntaxHighlighter.getTokenHighlights(SlangLexer.RBRACE))

        val uncolored = SlangSyntaxHighlighter.getTokenHighlights(TokenType.WHITE_SPACE)
        assertTrue(uncolored.isEmpty())
        assertSame(uncolored, SlangSyntaxHighlighter.getTokenHighlights(TokenType.BAD_CHARACTER))
    }

    @Test
    fun sharingTheHighlighterDoesNotShareLexerState() {
        val factory = SlangSyntaxHighlighterFactory()
        val highlighter = factory.getSyntaxHighlighter(null, null)

        assertSame(highlighter, HighlightingSettingsPage().highlighter)
        assertNotSame(highlighter.highlightingLexer, highlighter.highlightingLexer)
    }
}
