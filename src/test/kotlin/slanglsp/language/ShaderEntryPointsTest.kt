package slanglsp.language

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class ShaderEntryPointsTest {
    @Test
    fun collectsEntryPointNamesStagesAndOffsetsInSourceOrder() {
        val source =
            """
            [shader(/* stage */ "compute")]
            [numthreads(8, 8, 1)]
            void main(uint3 id : SV_DispatchThreadID) {}

            [numthreads(1, 1, 1)]
            [shader("compute")]
            public func clear() -> void {}

            [shader("vertex")]
            float4 draw(float3 position : POSITION) : SV_Position { return float4(position, 1); }

            [shader("pixel")]
            float4 light() : SV_Target { return 1; }

            [shader("fragment")]
            float4 overlay() : SV_Target { return 0; }

            [[NumThreads(8), Shader("compute")]]
            void grouped() {}
            """.trimIndent()

        val expected = listOf(
            "main" to "compute",
            "clear" to "compute",
            "draw" to "vertex",
            "light" to "fragment",
            "overlay" to "fragment",
            "grouped" to "compute",
        ).map { (name, stage) -> ShaderEntryPoint(name, source.indexOf("$name("), listOf(stage)) }
        assertEquals(expected, SourceDeclarations(source).entryPoints())
    }

    @Test
    fun ignoresPlainMainCommentsStringsAndNonFunctionAttributes() {
        val source =
            """
            // [shader("compute")] void notAnEntryPoint() {}
            /* [shader("vertex")] float4 notAnEntryPoint() { return 0; } */
            String text = "[shader(\"fragment\")] void notAnEntryPoint() {}";
            [shader("node")] int value = helper();
            [shader("mesh")] struct NotAFunction {};
            [shader("not_a_stage")] void unknown() {}
            [shader("closesthit", 1)] void invalidAttribute() {}
            [[shader("compute"), NumThreads(8)] void incompleteAttribute() {}
            #define SHADER \
                [shader("compute")] void macroBody() {}
            [numthreads(1, 1, 1)] void main() {}
            """.trimIndent()

        assertEquals(emptyList<ShaderEntryPoint>(), SourceDeclarations(source).entryPoints())
    }

    @Test
    fun skipsKnownInactiveBranchesAndKeepsSourceOffsetsAcrossUnknownConditions() {
        val source =
            """
            #if (0) // disabled
            [shader("compute")] void disabled() {}
            #if 1
            [shader("compute")] void nestedDisabled() {}
            #endif
            #elif 1
            [shader("vertex")] void draw() {}
            #else
            [shader("compute")] void unreachable() {}
            #endif
            #if FEATURE
            [shader("fragment")] void optionalShader() {}
            #elif 0
            [shader("compute")] void never() {}
            #else
            [shader("compute")] void fallback() {}
            #endif
            #if OTHER_FEATURE
            [shader("compute")]
            #else
            void unattributed() {}
            #endif
            """.trimIndent()

        val expected = listOf("draw" to "vertex", "optionalShader" to "fragment", "fallback" to "compute")
            .map { (name, stage) -> ShaderEntryPoint(name, source.indexOf("$name("), listOf(stage)) }
        assertEquals(expected, SourceDeclarations(source).entryPoints())
    }
}
