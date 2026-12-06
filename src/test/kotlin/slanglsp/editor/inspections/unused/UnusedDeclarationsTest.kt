package slanglsp.editor.inspections.unused

import com.intellij.openapi.util.TextRange
import org.eclipse.lsp4j.SymbolKind
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.editor.inspections.DeclarationPrefixes
import slanglsp.editor.inspections.unused.UnusedDeclarations.locals

internal class UnusedDeclarationsTest {
    @Test
    fun discoversLocalsWithoutTreatingExpressionsOrParametersAsDeclarations() {
        val code =
            """
                (float parameter) {
                    float unused;
                    const float initialized = call(parameter);
                    Thing object;
                    var inferred = 1;
                    let inferredToo = 2;
                    for (int index = 0; index < 2; index++) {
                        float nested;
                    }
                    return object;
                    call(parameter);
                    object.field = 1; // float comment;
                    string text = "float fake;";
                }
                
                """
                .trimIndent()

        val locals = locals(code, 0, code.length)
        Assertions.assertEquals(
            listOf("unused", "initialized", "object", "inferred", "inferredToo", "index", "nested", "text"),
            locals.map { it.name })

        for ((name, _, range) in locals) {
            Assertions.assertEquals(name, range.substring(code))
        }
    }

    @Test
    fun protectsEntryPointsAndExternalContracts() {
        fun isExternal(name: String, prefix: String) = DeclarationPrefixes(prefix).at(prefix.length).isExternal(name)

        Assertions.assertTrue(isExternal("main", "float "))
        Assertions.assertTrue(isExternal("compute", "[shader(\"compute\")]\n[numthreads(1,1,1)] void "))
        Assertions.assertTrue(isExternal("api", "[__extern_cpp] float "))
        Assertions.assertFalse(isExternal("api", "public struct "))
        Assertions.assertTrue(isExternal("api", "export float "))
        Assertions.assertFalse(isExternal("helper", "private float "))
    }

    @Test
    fun prefixFactsRespectStatementAndRecoveredWordBoundaries() {
        val source = "static const int first = 0, second = 1; int third; [shaderExtra] void other"
        val prefixes = DeclarationPrefixes(source)
        Assertions.assertFalse(prefixes.at(source.indexOf("third")).staticConstant)
        Assertions.assertTrue(prefixes.at(source.indexOf("second")).staticConstant)
        Assertions.assertTrue(prefixes.at(source.indexOf("first")).staticConstant)
        Assertions.assertFalse(prefixes.at(source.indexOf("second"), source.indexOf("const")).staticConstant)
        Assertions.assertTrue(prefixes.at(source.indexOf("Extra")).isExternal("other"))
        Assertions.assertFalse(prefixes.at(source.indexOf("other")).isExternal("other"))
    }

    @Test
    fun ignoresFunctionPrototypes() {
        Assertions.assertTrue(locals("(float arg);", 0, 12).isEmpty())
    }

    @Test
    fun countsInputUsesThroughTheCompleteBody() {
        val body = """
            (int repeated, int defaulted, int unused, int later, int withDefault = defaulted) {
                if (true) { repeated += repeated; }
                later++;
        """.trimIndent()

        fun unusedInputs(code: String): List<String> = buildList {
            UnusedDeclarations.Function(0, code.length, namedSyntax = false)
                .collectUnusedCandidates(code, this, includeParameters = true, parameterOwner = 0)
        }.filter { it.kind == "parameter" }.map { it.name }

        Assertions.assertEquals(emptyList<String>(), unusedInputs(body))
        Assertions.assertEquals(listOf("unused", "withDefault"), unusedInputs("$body\n}\nvoid next() { unused(); }"))
    }

    @Test
    fun dropsStrongRetentionWhenLazyFactsExceedTheirBudget() {
        val text = "(int unused) {\n" + (0..<6).joinToString("") { "int value$it;\n" } + "}"
        val memo = DeclarationFacts.Memo(2_400)
        val first = UnusedDeclarations.Function(0, text.length, namedSyntax = false, memo = memo)
        val second = UnusedDeclarations.Function(0, text.length, namedSyntax = false, memo = memo)
        fun symbol(name: String, function: UnusedDeclarations.Function) =
            DeclarationFacts.Symbol(
                name, SymbolKind.Function, TextRange.EMPTY_RANGE, text.length,
                external = false, staticConstant = false, implementsInterface = false, function, children = emptyList(),
            )
        val facts = listOf(symbol("first", first), symbol("second", second))
        memo.remember(facts)
        val syntax = first.parameterSyntax(text)
        val firstLocals = first.localDeclarations(text, prepareUnusedInputs = true)
        Assertions.assertEquals(6, firstLocals.size)
        Assertions.assertSame(facts, memo.retained)

        val secondLocals = second.localDeclarations(text)
        Assertions.assertEquals(6, secondLocals.size)
        Assertions.assertNull(memo.retained)
        Assertions.assertSame(facts, memo.get())
        Assertions.assertSame(syntax, first.parameterSyntax(text))
        Assertions.assertSame(firstLocals, first.localDeclarations(text))
        Assertions.assertSame(secondLocals, second.localDeclarations(text))
    }
}
