package slanglsp.editor.inspections.unused

import com.intellij.openapi.util.TextRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

internal class UnusedParameterRemovalTest {
    @Test
    fun computesEligibilityByOwnerAndStillRequiresAModuleHeader() {
        val source = """
            module sample;
            internal /* keep */ void local(float first, float second) {}
            public void exported(float third) {}
        """.trimIndent()
        val local = source.indexOf("local(")
        val exported = source.indexOf("exported(")
        fun parameter(name: String, owner: Int) = UnusedSymbolsAnnotator.Candidate(
            name, "parameter", TextRange.from(source.indexOf(name), name.length), owner,
        )
        val candidates = listOf(parameter("first", local), parameter("second", local), parameter("third", exported))
        assertEquals(setOf(local), UnusedParameterRemoval.eligibleOwners(source, candidates))
        val unnamed = source.replace("module sample;", " ".repeat("module sample;".length))
        assertEquals(emptySet<Int>(), UnusedParameterRemoval.eligibleOwners(unnamed, candidates))
    }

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
        for (expression in listOf("next()", "i++", "i = 1", "ptr[0]", "ptr[index(1, 2)]", "i")) {
            val text = "${prefix}void caller() { helper($expression); }"
            val conflict = assertInstanceOf(UnusedParameterRemoval.Plan.SideEffects::class.java, plan(text))
            assertEquals(expression, conflict.arguments.values.single().single().substring(text))
        }
        for (text in listOf(
            "${prefix}void helper() {}",
            "${prefix}void caller() { let value = helper; }",
            "${prefix}void caller() { helper(/* keep this */ 2); }",
            "${prefix}void caller() { helper(ptr[index(1 < 2, 0)]); }",
            "${prefix}void caller() { helper(ptr[index(1, 2]); }",
            "${prefix}void caller() { helper(next(), ); }",
            "$prefix#define CALL helper(1)",
            prefix.removePrefix("module sample;\n"),
            prefix.replace("void helper", "public void helper"),
            prefix.replace("void helper", "public // ;\nvoid helper"),
        )) {
            assertEquals(UnusedParameterRemoval.Plan.Unsupported, plan(text), text)
        }
        assertEquals(
            UnusedParameterRemoval.Plan.Unsupported,
            plan("${prefix}void caller() { helper(1); }") { false },
        )
    }

    @Test
    fun preservesCommentsTouchingEditBoundaries() {
        val text = "module sample;\nvoid helper(int kept, int unused) {}\nvoid caller() { helper(1/* left */, 2/* right */); }"
        val edits = assertInstanceOf(UnusedParameterRemoval.Plan.Edits::class.java, plan(text))
        assertEquals(
            "module sample;\nvoid helper(int kept) {}\nvoid caller() { helper(1/* left *//* right */); }",
            apply(text, edits),
        )
    }

    @Test
    fun rejectsLocalConflictsBeforeVerifyingAnyFile() {
        val primary = "module sample;\nvoid helper(int kept, int unused) {}\nvoid caller() { helper(1, 2); }"
        for (call in listOf("helper(1, /* preserve this */ 2)", "helper(1, helper(2, 3))")) {
            val sources = mapOf("sample" to primary, "part" to "implementing sample;\nvoid other() { $call; }")
            val plan = UnusedParameterRemoval.plan(
                sources, "sample", primary.indexOf("helper"), TextRange.from(primary.indexOf("unused"), "unused".length),
            ) { _, _ ->
                error("Local conflicts must be rejected before definition requests")
            }
            assertEquals(UnusedParameterRemoval.Plan.Unsupported, plan)
        }
    }

    @Test
    fun rejectsUnsupportedDeclarationsBeforeVisitingTheModule() {
        for (primary in listOf(
            "module sample;\npublic void helper(int unused) {}",
            "module sample;\nvoid helper(int /* keep */ unused) {}",
        )) {
            val texts = object : AbstractMap<String, String>() {
                override val size: Int get() = 1

                override fun get(key: String): String? = primary.takeIf { key == "sample" }

                override val entries: Set<Map.Entry<String, String>>
                    get() = error("An unsupported declaration should stop planning before visiting other files")
            }
            val plan = UnusedParameterRemoval.plan(
                texts, "sample", primary.indexOf("helper"), TextRange.from(primary.indexOf("unused"), "unused".length),
            ) { _, _ ->
                error("An unsupported declaration should not trigger definition requests")
            }
            assertEquals(UnusedParameterRemoval.Plan.Unsupported, plan)
        }
    }

    @Test
    fun checksScopeInFilesWithoutCallSitesBeforeVerifyingCalls() {
        val primary = "module sample;\nvoid helper(int unused) {}"
        val caller = "implementing sample;\nvoid other() { if (true) { helper(1); } helper(2); helperSuffix(3); }"
        val unrelated = "implementing sample;\n// #define import\nvoid other() { let word = \"using\"; }"
        fun plan(part: String, verify: (String, List<Int>) -> Boolean) = UnusedParameterRemoval.plan(
            mapOf("sample" to primary, "caller" to caller, "part" to part),
            "sample", primary.indexOf("helper"), TextRange.from(primary.indexOf("unused"), "unused".length),
            verify,
        )

        assertInstanceOf(UnusedParameterRemoval.Plan.Edits::class.java, plan(unrelated) { file, offsets ->
            assertEquals("caller", file)
            assertEquals(listOf(caller.indexOf("helper(1)"), caller.indexOf("helper(2)")), offsets)
            true
        })
        for (part in listOf("$unrelated\n#define FLAG", "$unrelated\nimport external;", "void other() {}")) {
            assertEquals(UnusedParameterRemoval.Plan.Unsupported, plan(part) { _, _ ->
                error("An unsupported module file should stop planning before definition requests")
            })
        }
    }

    @Test
    fun inspectionDistinguishesInputsFromOutputsAndDeclarations() {
        val traditional = "(int used, in int unused, out int output, int fromDefault = used) { int local; output = used; }"
        val modern = "(used : int, unused : float, output : in out int) -> int { return used; }"
        val declaration = "(int unused);"

        val traditionalCandidates = candidates(
            UnusedDeclarations.Function(0, traditional.lastIndex, namedSyntax = false), traditional,
        )
        assertEquals(
            listOf("local" to "variable", "unused" to "parameter", "fromDefault" to "parameter"),
            traditionalCandidates.map { it.name to it.kind },
        )
        assertEquals(listOf(null, 0, 0), traditionalCandidates.map { it.parameterOwner })
        assertEquals(
            listOf("unused"),
            candidates(UnusedDeclarations.Function(0, modern.length, namedSyntax = true), modern).map { it.name },
        )
        assertEquals(
            emptyList<UnusedSymbolsAnnotator.Candidate>(),
            candidates(UnusedDeclarations.Function(0, declaration.length, namedSyntax = false), declaration),
        )

        for (code in listOf("(int unused) {", "(int unused) {\n#if 0\n#endif\n}")) {
            val function = UnusedDeclarations.Function(0, code.length, namedSyntax = false)
            assertEquals(listOf("unused"), function.parameterSyntax(code).parameters.map { it.name })
            assertEquals(emptyList<UnusedSymbolsAnnotator.Candidate>(), candidates(function, code))
        }
    }

    @Test
    fun reusesLiveNamingFactsWithoutReadingTheBodyAgain() {
        val code = "(used : int, unused : int, output : out int) -> int { int local; return used; }"
        var canReadSource = true
        val source = object : CharSequence {
            override val length: Int get() = code.length
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = code.subSequence(startIndex, endIndex)

            override fun get(index: Int): Char {
                check(canReadSource) { "Unused collection should reuse the body facts from Naming" }
                return code[index]
            }
        }
        val function = UnusedDeclarations.Function(0, code.lastIndex, namedSyntax = true)
        val syntax = function.parameterSyntax(source)
        val local = function.localDeclarations(source, prepareUnusedInputs = true).single()

        canReadSource = false
        val unusedCandidates = candidates(function, source)
        assertEquals(listOf("local", "unused"), unusedCandidates.map { it.name })
        assertSame(local, unusedCandidates.first())
        assertSame(syntax, function.parameterSyntax(source))
    }

    private fun candidates(
        function: UnusedDeclarations.Function,
        text: CharSequence,
    ): List<UnusedSymbolsAnnotator.Candidate> = buildList {
        function.collectUnusedCandidates(text, this, includeParameters = true, parameterOwner = 0)
    }

    private fun plan(text: String, verify: (List<Int>) -> Boolean = { true }): UnusedParameterRemoval.Plan<String> =
        UnusedParameterRemoval.plan(
            mapOf("sample" to text), "sample", text.indexOf("helper"),
            TextRange.from(text.indexOf("unused"), "unused".length),
        ) { _, offsets -> verify(offsets) }

    private fun apply(text: String, plan: UnusedParameterRemoval.Plan.Edits<*>): String =
        plan.ranges.values.single().fold(text) { source, range -> source.removeRange(range.startOffset, range.endOffset) }
}
