package slanglsp.editor.navigation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class FunctionRedeclarationsTest {
    @Test
    fun locatesBindingAttributesAfterLabelsAndBeforeShaderModifiers() {
        val source = """
            struct Body {
                public column_major float4x4 world;
                private row_major float4x4 local;
                nointerpolation uint id : TEXCOORD;
            };
            groupshared uint counts[64];
            void f(int n) { switch (n) { case 1: let scale = 2; break; default: break; } }
        """.trimIndent()
        val starts = mapOf(
            "world" to "public", "local" to "private", "id :" to "nointerpolation",
            "counts" to "groupshared", "scale" to "let",
        ).mapKeys { source.indexOf(it.key) }.mapValues { source.indexOf(it.value) }
        val scanner = FunctionRedeclarations.Scanner(FunctionRedeclarations.tokenize(source))
        assertEquals(starts, scanner.bindingDeclarationStarts(starts.keys))
    }

    @Test
    fun indexesOnlyTheActualFunctionNameAndKeepsHeaderRecovery() {
        val source = """
            interface Example {
                Tuple<Optional<float>, Optional<int>> first();
                float unfinished(
                #if ENABLED
                float next(float value);
                #endif
            }
        """.trimIndent()
        val tokens = FunctionRedeclarations.tokenize(source)
        val indexed = FunctionRedeclarations.Scanner(tokens)
        val direct = FunctionRedeclarations.Scanner(tokens, indexHeaders = false)
        for ((text, start) in tokens.asReversed()) {
            assertEquals(direct.at(start), indexed.at(start), text)
        }
        assertNull(indexed.at(source.indexOf("Optional")))
        assertNull(indexed.at(source.indexOf("unfinished")))
        assertNotNull(indexed.at(source.indexOf("first")))
        assertNotNull(indexed.at(source.indexOf("next")))
    }

    @Test
    fun separatesComparisonDefaultsAndSkipsParenthesizedOperatorsInGenericTypes() {
        val source = """
            func compare(flag: bool = 0 < 1 && 1 < 2 && 2 < 3, limit: int = 0) -> bool { return flag; }
            func convert<T>(input: Tuple<T, Optional<vector<float, (2 > 1 ? 2 : 1)>>>) -> T;
        """.trimIndent()
        val tokens = FunctionRedeclarations.tokenize(source)
        val compareOffset = source.indexOf("compare")
        val convertOffset = source.indexOf("convert")

        assertEquals(
            listOf(listOf("bool"), listOf("int")),
            FunctionRedeclarations.atSymbols(tokens, listOf(compareOffset)).getValue(compareOffset).signature.parameters,
        )
        val sites = FunctionRedeclarations.atSymbols(tokens, listOf(compareOffset, convertOffset))
        val convert = sites.getValue(convertOffset)
        assertEquals(listOf("T"), convert.genericNames)
        assertEquals(listOf(source.indexOf("input")), convert.parameterOffsets)
        assertEquals(listOf("$0"), convert.signature.result)
    }
}
