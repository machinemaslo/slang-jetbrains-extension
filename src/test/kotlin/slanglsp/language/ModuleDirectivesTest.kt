package slanglsp.language

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class ModuleDirectivesTest {
    @Test
    fun preservesTheDifferentCandidatesForIncludesAndImports() {
        val sources = listOf("render_core.slang", "render_core.slang.md", "render-core.slang", "render-core.slang.md")
        val literal = "render_core.slang.md"
        assertEquals(sources, ModuleDirectives.sourceFileNames("render_core"))
        assertEquals(
            listOf(sources, listOf(literal)),
            ModuleDirectives.includeFileNames("module owner;\n__include render_core;\n__include \"$literal\";"),
        )
        assertEquals(
            listOf(
                ModuleDirectives.FileLookup(
                    listOf(
                        "render_core.slang", "render_core.slang.md", "render_core.slang-module",
                        "render-core.slang", "render-core.slang.md", "render-core.slang-module",
                    ),
                    listOf("render_core"),
                ),
                ModuleDirectives.FileLookup(sources, listOf("render_core")),
            ),
            ModuleDirectives.fileLookups("import render_core;\n__include render_core;"),
        )
    }

    @Test
    fun bypassesCompilerLookupReuseForLiteralMarkdownImports() {
        assertNull(ModuleDirectives.fileLookups("""import "guide.md";"""))
        assertNull(ModuleDirectives.fileLookups("""__include "guide.slang.md";"""))
    }
}
