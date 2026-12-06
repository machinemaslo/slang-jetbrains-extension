package slanglsp.editor.inspections.unused

import com.intellij.openapi.util.TextRange
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.editor.inspections.unused.UnusedRemoval.range
import slanglsp.editor.navigation.UsageCandidates
import slanglsp.language.generics.GenericTokens

internal class UnusedRemovalTest {
    @Test
    fun removesWholeDeclarationsAndPreservesNeighbors() {
        val function =
            "// preceding comment\n[noinline]\nfloat unused() { if (true) { return 1; } return 0; }\nfloat kept;\n"
        val range: TextRange? = range(function, "unused", "function")
        Assertions.assertNotNull(range)
        Assertions.assertEquals(
            "// preceding comment\nfloat kept;\n",
            function.substring(0, range!!.startOffset) + function.substring(range.endOffset))
        for (declaration in
            arrayOf(
                "struct Unused { float value; };",
                "enum Unused { A, B };",
                "float Unused = 1.0;",
                "static const float Unused = -2.0;",
                "static const String Unused = \"Hello\\nmispellled shader\";")) {
            val kind =
                if (declaration.startsWith("struct")) "struct"
                else if (declaration.startsWith("enum")) "enum" else "variable"
            val source = "$declaration\nfloat kept;\n"
            Assertions.assertEquals(declaration + "\n", range(source, "Unused", kind)!!.substring(source))
        }
        val locals = "void f() { float unused; float used = 1; return; }"
        Assertions.assertEquals("float unused;", range(locals, "unused", "variable")!!.substring(locals))
        val field = "struct S { float unused; float used; }"
        Assertions.assertEquals("float unused;", range(field, "unused", "field")!!.substring(field))
    }

    @Test
    fun expandsOnlyWhenBothSidesOfTheLineAreBlank() {
        val isolated = "\tfloat unused; \t\r\nfloat kept;"
        Assertions.assertEquals("\tfloat unused; \t\r\n", range(isolated, "unused", "variable")?.substring(isolated))
        val withNeighbor = "\tfloat unused; float kept;\r\n"
        Assertions.assertEquals("float unused;", range(withNeighbor, "unused", "variable")?.substring(withNeighbor))
        val withComment = "float unused; // keep\n"
        Assertions.assertEquals("float unused;", range(withComment, "unused", "variable")?.substring(withComment))
        val lastLine = "float kept;\n   float unused;  "
        Assertions.assertEquals("   float unused;  ", range(lastLine, "unused", "variable")?.substring(lastLine))
    }

    @Test
    fun rejectsSideEffectsSharedDeclarationsAndControlHeaders() {
        for (source in
            arrayOf(
                "float unused = sideEffect();",
                "String unused = \"hello\" + sideEffect();",
                "float unused = buffer[0];",
                "float unused = ++counter;",
                "float unused, used;",
                "float used, unused;",
                "for (float unused = 0; ; ) {}",
                "if (true) float unused;",
                "#define DECL float\nDECL unused;",
                "struct unused {} instance;",
                "struct unused {}instance;",
                "struct unused {}\ninstance;",
                "float unused = { 1, 2 };")) {
            Assertions.assertNull(
                range(source, "unused", if (source.startsWith("struct")) "struct" else "variable"), source)
        }
    }

    @Test
    fun ignoresCommentsAndStringsWhenFindingUsageOffsetsAndRemovalRanges() {
        val source = """
            // unused
            float unused;
            String label = "unused";
            float unusedSuffix;
            float live = unusedSuffix;
        """.trimIndent()
        val candidates = UsageCandidates.index(source, setOf("unused", "unusedSuffix"))
        val offset = source.indexOf("unused;")
        val candidate = UnusedSymbolsAnnotator.Candidate("unused", "variable", TextRange.from(offset, "unused".length))

        Assertions.assertEquals(listOf(offset), candidates["unused"])
        Assertions.assertEquals(
            listOf(source.indexOf("unusedSuffix"), source.lastIndexOf("unusedSuffix")),
            candidates["unusedSuffix"],
        )
        Assertions.assertEquals("float unused;\n", range(source, candidate)?.substring(source))
    }

    @Test
    fun sharesPrefixChecksAcrossSiblingsAndResetsAtCodeBoundaries() {
        val siblings = mutableListOf<UnusedSymbolsAnnotator.Candidate>()
        val source = buildString {
            append("int ")
            repeat(512) { i ->
                if (i > 0) append(", ")
                val name = "sibling$i"
                siblings.add(UnusedSymbolsAnnotator.Candidate(name, "variable", TextRange.from(length, name.length)))
                append(name)
            }
            append(";\nint /* # ; */ directive;\nint /* ( */ parenthesized;\nint removable = -2;\n")
        }
        val ranges = UnusedRemoval.Ranges(source, GenericTokens.lex(source))

        Assertions.assertNull(ranges.range(candidate(source, "directive", "variable")))
        for (sibling in siblings.asReversed()) {
            Assertions.assertNull(ranges.range(sibling), sibling.name)
        }
        Assertions.assertNull(ranges.range(candidate(source, "parenthesized", "variable")))
        Assertions.assertEquals(
            "int removable = -2;\n",
            ranges.range(candidate(source, "removable", "variable"))?.substring(source),
        )
    }

    @Test
    fun skipsMatchedBodiesWhilePreservingRecoveryAndSuffixChecks() {
        val source = """
            struct Outer {
                struct Inner { int value; };
            };
            void /* ( */ recovered() { ([)]; }
            void broken() { if (x] { } }
            void interrupted() { #; }
            struct WithSibling {}
                *instance;
            struct WithoutSibling {}
            int next;
        """.trimIndent()
        val ranges = UnusedRemoval.Ranges(source, GenericTokens.lex(source))
        fun removal(name: String, kind: String) = ranges.range(candidate(source, name, kind))?.substring(source)

        Assertions.assertEquals("struct Outer {\n    struct Inner { int value; };\n};\n", removal("Outer", "struct"))
        Assertions.assertEquals("    struct Inner { int value; };\n", removal("Inner", "struct"))
        Assertions.assertEquals("void /* ( */ recovered() { ([)]; }\n", removal("recovered", "function"))
        Assertions.assertNull(removal("broken", "function"))
        Assertions.assertNull(removal("interrupted", "function"))
        Assertions.assertNull(removal("WithSibling", "struct"))
        Assertions.assertEquals("struct WithoutSibling {}\n", removal("WithoutSibling", "struct"))
    }

    companion object {
        private fun range(text: String, name: String, kind: String): TextRange? {
            return range(text, candidate(text, name, kind))
        }

        private fun candidate(text: String, name: String, kind: String): UnusedSymbolsAnnotator.Candidate =
            UnusedSymbolsAnnotator.Candidate(name, kind, TextRange.from(text.indexOf(name), name.length))
    }
}
