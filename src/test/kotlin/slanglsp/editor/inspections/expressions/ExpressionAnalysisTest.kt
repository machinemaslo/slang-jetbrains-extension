package slanglsp.editor.inspections.expressions

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class ExpressionAnalysisTest {
    @Test
    fun divisionRequiresIntegerOperandsAndImplicitFloatingPointDestination() {
        val source = """
            float ratio(int n, int d) {
                float a = 1 / 2;
                a = n / 4;
                return n / d;
            }
        """.trimIndent()
        assertEquals(
            source.indices.filter { source[it] == '/' }.map { ExpressionFinding(ExpressionIssue.DIVISION, it) },
            expressionFindings(source),
        )
        clean("""
            float ratio(float n, int d) {
                int i = 1 / 2;
                float a = 4 / 2;
                float b = 1 / 0;
                float c = 1.0 / d;
                float e = float(i / d);
                return n / d;
            }
            float unknown() { return external / 2; }
            float shadow(int n) { { float n = 1; float q = n / 2; } return 0; }
            float exact(int n) { return n / n; }
            float zeroDivisor(int n) { int d = 0; return n / d; }
            float uninitialized() { int n; return n / 3; }
            half narrowing(int n) { return n / 3; }
        """)
    }

    @Test
    fun zeroNormalizationUsesScalarOrMatchingVectorOverloads() {
        val source = """
            float3 normal() {
                float3 n = normalize(float3(0.0f, 0, 0.0));
                return normalize(float3(0));
            }
        """.trimIndent()
        assertEquals(
            listOf(source.indexOf("normalize"), source.lastIndexOf("normalize"))
                .map { ExpressionFinding(ExpressionIssue.NORMALIZE, it) },
            expressionFindings(source),
        )
        clean("""
            float3 normal(float x) {
                float3 a = normalize(float3(0, x, 0));
                float3 b = normalize(float3(0, 1, 0));
                return normalize(float3(0, 1, 2));
            }
        """)
        clean("float3 member() { return obj.normalize(float3(0)); }")
        val scalar = "float f() { return normalize(0); }"
        assertEquals(listOf(ExpressionFinding(ExpressionIssue.NORMALIZE, scalar.indexOf("normalize"))), expressionFindings(scalar))
        clean("float f() { return normalize(0.01); }")
        clean("half f() { return normalize(0); }")
        clean("float3 f() { return normalize(float3(0, 0)); }")
        clean("""
            float3 normal() { return normalize(float3(0)); }
            float3 normalize(float3 v) { return v; }
        """)
    }

    @Test
    fun saturateRequiresACompleteScalarComparison() {
        val source = """
            bool high(float x) { return saturate(x) > 1.0; }
            void low(float x) { if (saturate(x) < 0) {} }
        """.trimIndent()
        assertEquals(
            listOf(source.indexOf('>'), source.indexOf('<')).map { ExpressionFinding(ExpressionIssue.SATURATE, it) },
            expressionFindings(source),
        )
        clean("""
            bool high(float x) { return saturate(x) >= 1; }
            bool low(float x) { return saturate(x) < 0.1; }
            bool sum(float x) { return saturate(x) > 1 - x; }
            bool vector(float2 x) { return any(saturate(x) > 1); }
        """)
        clean("bool member(float x) { return object.saturate(x) > 1; }")
        clean("float saturate(float x) { return x; } bool f(float x) { return saturate(x) > 1; }")
    }

    @Test
    fun saturationSurvivesOnlyUntilTheNextStatement() {
        val source = """
            void high(float x) { float weight = saturate(x); if (weight > 1.0) {} }
            bool low(float x) { float w; w = saturate(x); return w < 0; }
        """.trimIndent()
        assertEquals(
            listOf(source.indexOf('>'), source.indexOf('<')).map { ExpressionFinding(ExpressionIssue.SATURATE, it) },
            expressionFindings(source),
        )
        clean("""
            bool changed(float x) { float w = saturate(x); w = x; return w > 1; }
            bool aliased(float x) { float w = saturate(x); mutate(w); return w > 1; }
            bool escaped(float x) { float w = saturate(x); float y = mutate(w); return w > 1; }
            bool increment(float x) { float w = saturate(x); w++; return w > 1; }
            bool shadow(float x) { float w = saturate(x); { float w = x; if (w > 1) return true; } return false; }
            bool branch(float x) { float w = saturate(x); if (x > 1) w = x; return w > 1; }
            bool boundary(float x) { float w = saturate(x); return w >= 1; }
            bool unknown() { float x; float w = saturate(x); return w > 1; }
        """)
    }

    @Test
    fun overwrittenCallResultIsReportedAtTheLocal() {
        val source = """
            float f(float distance) {
                float attenuation = calculateAttenuation(distance);
                attenuation = 1.0;
                return attenuation;
            }
        """.trimIndent()
        assertEquals(
            listOf(ExpressionFinding(ExpressionIssue.OVERWRITE, source.indexOf("attenuation"))),
            expressionFindings(source),
        )
        clean("""
            void f(float distance) {
                float a = calculate(distance); a = a + 1;
                float b = calculate(distance); b = consume(b);
                float c = calculate(distance); consume(c); c = 1.0;
                float d = calculate(distance); if (distance > 0) d = 1.0;
                float e = calculate(distance); { float e = 1.0; }
                float g = calculate(distance); g += 1.0;
            }
        """)
    }

    @Test
    fun overwriteRequiresAdjacentPureStoresToOneLocal() {
        val source = "void f() { int count = 1; /* comment */ count = 2; count = 3; }"
        assertEquals(
            listOf(source.indexOf("count"), source.indexOf("count = 2")).map { ExpressionFinding(ExpressionIssue.OVERWRITE, it) },
            expressionFindings(source),
        )
        clean("""
            int global;
            void f(int p) {
                p = 1; p = 2;
                global = 1; global = 2;
                int a = sideEffect(); a = consume(a);
                int b = 1; b = b + 1;
                int c = 1; consume(c); c = 2;
                int d = 1; if (p > 0) d = 2;
                int e = 1; { float e = 2; } e = 3;
                int i = 1; for (i = 2; i < 4; i++) {}
            }
        """)
    }

    @Test
    fun namedParametersAndShaderAttributes() {
        val source = """
            func ratio(n: int, d: int) -> float { return n / d; }
            [shader("fragment")] float main() : SV_Target { return 1 / 2; }
        """.trimIndent()
        assertEquals(
            source.indices.filter { source[it] == '/' }.map { ExpressionFinding(ExpressionIssue.DIVISION, it) },
            expressionFindings(source),
        )
    }

    @Test
    fun branchesCommentsAndBudgets() {
        val source = """
            #if 0
            float dead() { return 1 / 2; }
            #else
            // float ignored() { return 1 / 2; }
            float live() { return 1 / 2; }
            #endif
        """.trimIndent()
        assertEquals(listOf(ExpressionFinding(ExpressionIssue.DIVISION, source.lastIndexOf('/'))), expressionFindings(source))
        clean(source.replace("#if 0", "#ifdef UNKNOWN"))
        clean(" ".repeat(MAX_SOURCE_LENGTH) + source)
        clean(";".repeat(65_000) + "\n" + source)
    }

    private fun clean(source: String) {
        assertEquals(emptyList<ExpressionFinding>(), expressionFindings(source.trimIndent()))
    }
}
