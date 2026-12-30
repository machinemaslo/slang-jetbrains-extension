package slanglsp.editor.navigation.shaders

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
internal class ShaderFileIndexTest {
    @Test
    fun preservesEveryEntryAndItsUtf16OffsetUnderSharedKeys() {
        val source = """
            // 🌐 main() is not the target
            #pragma once
            module /* pipeline */ lighting;
            #if USE_COMPUTE
            [shader("compute")] void main() {}
            #else
            [[Shader("pixel")]] float4 main() : SV_Target { return 0; }
            #endif
            [shader("vertex")] float4 transform() { return 0; }
        """.trimIndent()
        val postings = shaderPostings("deferred.slang", source)
        val module = ShaderSymbol(ShaderKind.MODULE, "lighting", source.indexOf("lighting"), 3, null, emptyList())
        val compute = ShaderSymbol(ShaderKind.ENTRY, "main", source.indexOf("main()", source.indexOf("void")), 5,
            "lighting", listOf("compute"))
        val pixel = ShaderSymbol(ShaderKind.ENTRY, "main", source.lastIndexOf("main()"), 7,
            "lighting", listOf("fragment"))
        val vertex = ShaderSymbol(ShaderKind.ENTRY, "transform", source.indexOf("transform"), 9,
            "lighting", listOf("vertex"))
        val all = listOf(module, compute, pixel, vertex)
        assertEquals(all, postings["deferred.slang"])
        assertEquals(all, postings["lighting"])
        assertEquals(listOf(compute, pixel), postings["main"])
        assertEquals(listOf(compute), postings["compute"])
        assertEquals(listOf(pixel), postings["fragment"])
        assertEquals(listOf(pixel), postings["pixel"])
        assertEquals(listOf(vertex), postings["vertex"])
        assertEquals(listOf(vertex), postings["transform"])
    }

    @Test
    fun navigatesToTheParsedOperandOfQuotedAndQualifiedHeaders() {
        val quoted = """
            #define OWNER main
            implementing /* main */ "tree/main.slang.md";
            [shader("mesh")] void draw() {}
        """.trimIndent()
        val symbols = shaderPostings("piece.slang", quoted).getValue("main")
        assertEquals(ShaderKind.IMPLEMENTATION, symbols.first().kind)
        assertEquals(quoted.indexOf("main.slang"), symbols.first().offset)
        assertEquals("main", symbols.last().module)

        val dotted = "\uFEFFmodule pkg /* comment */ . resources;"
        val module = shaderPostings("package.slang", dotted).getValue("resources").single()
        assertEquals(dotted.indexOf("resources"), module.offset)
        assertEquals(ShaderKind.MODULE, module.kind)
    }

    @Test
    fun skipsKnownInactiveModuleHeadersWithoutShiftingLines() {
        val source = """
            #if 0
            module disabled;
            #else
            module graphics;
            #endif
            [shader("vertex")] void draw() {}
        """.trimIndent()
        val postings = shaderPostings("active.slang", source)
        assertFalse("disabled" in postings)
        val symbols = postings.getValue("graphics")
        assertEquals(listOf(4, 6), symbols.map { it.line })
        assertEquals(source.indexOf("graphics"), symbols.first().offset)
        assertEquals("graphics", symbols.last().module)
    }

    @Test
    fun indexesOnlySourceDeclarationsAndKeepsModuleOnlyFiles() {
        val text = """
            // module fake;
            import dep;
            [numthreads(1, 1, 1)] void main() {}
            #if 0
            [shader("compute")] void inactive() {}
            #endif
            /* [shader("vertex")] void commented() {} */
            #define HIDDEN [shader("compute")] void macro() {}
            [shader("unknown")] void unsupported() {}
        """.trimIndent()
        assertTrue(shaderPostings("main.slang", text).isEmpty())
        val postings = shaderPostings("utils.slang", "module utils;\npublic struct Material {};")
        assertEquals(setOf("utils", "utils.slang"), postings.keys)
        assertEquals(ShaderKind.MODULE, postings.getValue("utils").single().kind)
    }

    @Test
    fun deduplicatesOverlappingAliasesWithoutLosingAnyStages() {
        val text = """
            module compute;
            [shader("compute")][shader("pixel")] void compute() {}
            [shader("task")] void schedule() {}
        """.trimIndent()
        val postings = shaderPostings("compute.slang", text)
        assertEquals(3, postings.getValue("compute").size)
        val entry = postings.getValue("fragment").single()
        assertEquals(listOf("compute", "fragment"), entry.stages)
        assertEquals(entry, postings.getValue("pixel").single())
        assertEquals(postings.getValue("task"), postings.getValue("amplification"))
        assertFalse("shader" in postings)
    }

    @Test
    fun roundTripsOffsetsLinesAndStagesThroughTheIndexFormat() {
        val symbols = listOf(
            ShaderSymbol(ShaderKind.MODULE, "lighting", 9, 1, null, emptyList()),
            ShaderSymbol(ShaderKind.IMPLEMENTATION, "lighting", 32, 2, null, emptyList()),
            ShaderSymbol(ShaderKind.ENTRY, "main", 495_329, 99_888, "lighting", listOf("compute", "fragment")),
            ShaderSymbol(ShaderKind.ENTRY, "trace", 495_530, 99_890, null, listOf("raygeneration")),
        )
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { ShaderSymbolStorage.save(it, symbols) }
        val input = DataInputStream(ByteArrayInputStream(bytes.toByteArray()))
        assertEquals(symbols, ShaderSymbolStorage.read(input))
        assertEquals(-1, input.read())
    }
}
