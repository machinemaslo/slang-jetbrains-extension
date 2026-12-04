package slanglsp.editor.inspections.unused

import com.intellij.openapi.util.TextRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

internal class UnusedParameterRemovalTest {
    @Test
    fun removesFirstMiddleLastAndOnlyArgumentsFromEveryCall() {
        for ((params, args, expectedParams, expectedArgs) in listOf(
            listOf("int unused, int a, int b", "1, 2, 3", "int a, int b", "2, 3"),
            listOf("int a, int unused, int b", "1, 2, 3", "int a, int b", "1, 3"),
            listOf("int a, int b, int unused", "1, 2, -3", "int a, int b", "1, 2"),
            listOf("bool unused", "true", "", ""),
        )) {
            val text = "module sample;\nvoid helper($params) {}\nvoid caller() { helper($args); helper($args); }"
            val plan = plan(text) { offsets ->
                assertEquals(listOf(text.indexOf("helper", text.indexOf("caller")), text.lastIndexOf("helper")), offsets)
                true
            }
            assertEquals(
                "module sample;\nvoid helper($expectedParams) {}\nvoid caller() { helper($expectedArgs); helper($expectedArgs); }",
                apply(text, assertInstanceOf(UnusedParameterRemoval.Plan.Edits::class.java, plan)),
            )
        }
    }

    @Test
    fun handlesModernSyntaxAndNestedCallsInRetainedArguments() {
        val text = """
            module sample;
            func helper(used : int, unused : int) -> int { return used; }
            int caller() { return helper(helper(1, 2), 3); }
        """.trimIndent()
        val plan = assertInstanceOf(UnusedParameterRemoval.Plan.Edits::class.java, plan(text))
        assertEquals(
            """
                module sample;
                func helper(used : int) -> int { return used; }
                int caller() { return helper(helper(1)); }
            """.trimIndent(),
            apply(text, plan),
        )
    }

    @Test
    fun refusesPotentialSideEffectsAndUncertainSignatures() {
        val prefix = "module sample;\nvoid helper(int unused) {}\n"
        for (expression in listOf("next()", "i++", "i = 1", "ptr[0]", "i")) {
            val text = prefix + "void caller() { helper($expression); }"
            val conflict = assertInstanceOf(UnusedParameterRemoval.Plan.SideEffects::class.java, plan(text))
            assertEquals(expression, conflict.arguments.values.single().single().substring(text))
        }
        for (text in listOf(
            prefix + "void helper() {}",
            prefix + "void caller() { let value = helper; }",
            prefix + "void caller() { helper(/* keep this */ 2); }",
            prefix + "#define CALL helper(1)",
            prefix.removePrefix("module sample;\n"),
            prefix.replace("void helper", "public void helper"),
            prefix.replace("void helper", "public // ;\nvoid helper"),
        )) {
            assertEquals(UnusedParameterRemoval.Plan.Unsupported, plan(text), text)
        }
        assertEquals(
            UnusedParameterRemoval.Plan.Unsupported,
            plan(prefix + "void caller() { helper(1); }") { false },
        )
    }

    @Test
    fun inspectionDistinguishesInputsFromOutputsAndDeclarations() {
        val traditional = "(int used, in int unused, out int output, int fromDefault = used) { output = used; }"
        val modern = "(used : int, unused : float, output : in out int) -> int { return used; }"
        val declaration = "(int unused);"
        assertEquals(
            listOf("unused", "fromDefault"),
            UnusedDeclarations.parameters(traditional, 0, traditional.length, namedSyntax = false).map { it.name },
        )
        assertEquals(
            listOf("unused"),
            UnusedDeclarations.parameters(modern, 0, modern.length, namedSyntax = true).map { it.name },
        )
        assertEquals(emptyList<UnusedSymbolsAnnotator.Candidate>(), UnusedDeclarations.parameters(declaration, 0, declaration.length, false))
    }

    private fun plan(text: String, verify: (List<Int>) -> Boolean = { true }): UnusedParameterRemoval.Plan<String> =
        UnusedParameterRemoval.plan(
            mapOf("sample" to text), "sample", text.indexOf("helper"),
            TextRange.from(text.indexOf("unused"), "unused".length),
        ) { _, offsets -> verify(offsets) }

    private fun apply(text: String, plan: UnusedParameterRemoval.Plan.Edits<*>): String =
        plan.ranges.values.single().fold(text) { source, range -> source.removeRange(range.startOffset, range.endOffset) }
}
