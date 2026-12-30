package slanglsp.language.dependencies

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.indexing.FileBasedIndex
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.settings.project.ProjectSettings

internal class ShaderDependenciesTest {
    @Test
    fun persistsDistinctKindsAndGuardsSharingOneFilename() {
        val source = """
            import draw;
            #if MODE
            #include "draw.slang"
            #else
            __include "draw.slang";
            #endif
            import lib /* source */ . draw;
        """.trimIndent()
        val references = dependencyReferences(source).getValue("draw.slang")
        val storage = DependencyFileIndex().valueExternalizer
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { storage.save(it, references) }
        val restored = DataInputStream(bytes.toByteArray().inputStream()).use(storage::read)
        assertEquals(
            listOf(
                DependencyReference(DependencyKind.IMPORT, "draw", source.indexOf("draw;"), false),
                DependencyReference(DependencyKind.QUOTED_HEADER, "draw.slang", source.indexOf("draw.slang"), true),
                DependencyReference(DependencyKind.PART, "draw.slang", source.lastIndexOf("draw.slang"), true),
                DependencyReference(
                    DependencyKind.IMPORT, "lib/draw", source.indexOf("lib"), false, "lib /* source */ . draw".length,
                ),
            ),
            restored.sortedBy(DependencyReference::offset),
        )
    }

    @Test
    fun resolvesIndexedSitesAndTraversesTheDiamondAndCycleOnce() {
        val body = """
            // import paint;
            #define UNUSED import paint;
            const String note = "import paint;";
            /* 🌿 */ __exported import paint;
            import "paint.slang";
        """.trimIndent()
        withProject(
            "paint.slang" to "module paint; import top;",
            "left.slang" to body,
            "right.slang" to "import paint;",
            "top.slang" to "import left; import right;",
        ) { files ->
            runReadActionBlocking {
                val paint = files.getValue("paint.slang")
                val left = files.getValue("left.slang").virtualFile
                val right = files.getValue("right.slang").virtualFile
                val top = files.getValue("top.slang").virtualFile
                val postings = FileBasedIndex.getInstance().getFileData(dependencyIndex, left, project)
                assertEquals(2, postings.getValue("paint.slang").size)
                assertEquals(
                    listOf(
                        DependencySite(left, body.lastIndexOf("paint;"), "paint".length),
                        DependencySite(left, body.indexOf("paint.slang"), "paint.slang".length),
                        DependencySite(right, 7, "paint".length),
                    ),
                    ShaderDependencies.directImporters(paint),
                )
                assertEquals(setOf(left, right, top), ShaderDependencies.affectedFiles(paint))
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                val bytes = files.values.sumOf { it.virtualFile.length }
                assertEquals(setOf(left, right, top), ShaderDependencies.boundedImporters(paint, settings, 4, bytes))
                assertNull(ShaderDependencies.boundedImporters(paint, settings, 3, bytes))
                assertNull(ShaderDependencies.boundedImporters(paint, settings, 4, bytes - 1))
            }
        }
    }

    @Test
    fun previewBudgetIncludesGuardHeadersAndUnsavedGrowth() {
        withProject(
            "config.slangh" to "#define ENABLE 1",
            "types.slang" to "module types;",
            "main.slang" to "#include \"config.slangh\"\n#if ENABLE\nimport types;\n#endif",
        ) { files ->
            val types = files.getValue("types.slang")
            val config = files.getValue("config.slangh")
            val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
            val bytes = files.values.sumOf { it.virtualFile.length }
            fun importers(limit: Int) = runReadActionBlocking {
                ShaderDependencies.boundedImporters(types, settings, limit, bytes)
            }
            assertNull(importers(2))
            assertEquals(setOf(files.getValue("main.slang").virtualFile), importers(3))
            edit(config, "#define ENABLE 1\n// unsaved growth")
            assertNull(importers(3))
        }
    }

    @Test
    fun followsOnlyActivePartsOfTheDeclaringModule() {
        val primary = """
            module materials;
            #if 0
            __include unused;
            #elif 1
            __include parts . surface;
            #endif
        """.trimIndent()
        val surface = "implementing materials;\n__include \"nested.slang\";"
        val nested = "implementing \"materials.slang\";\n#include /* \"unused\" */ \\\n \"../base.slangh\""
        withProject(
            "entry.slang" to primary,
            "unused.slang" to "implementing materials;",
            "parts/surface.slang" to surface,
            "parts/nested.slang" to nested,
            "base.slangh" to "#pragma once",
            "client.slang" to "import entry;",
            "other/entry.slang" to "module materials;",
        ) { files ->
            runReadActionBlocking {
                val entry = files.getValue("entry.slang")
                val part = files.getValue("parts/surface.slang")
                val inner = files.getValue("parts/nested.slang")
                val base = files.getValue("base.slangh")
                val client = files.getValue("client.slang").virtualFile
                assertEquals(
                    listOf(DependencySite(entry.virtualFile, primary.indexOf("parts"), "parts . surface".length)),
                    ShaderDependencies.directImporters(part),
                )
                assertEquals(
                    listOf(DependencySite(part.virtualFile, surface.indexOf("nested"), "nested.slang".length)),
                    ShaderDependencies.directImporters(inner),
                )
                assertEquals(
                    listOf(DependencySite(inner.virtualFile, nested.indexOf("../base"), "../base.slangh".length)),
                    ShaderDependencies.directImporters(base),
                )
                assertEquals(
                    setOf(
                        DependencySite(client, 7, "entry".length),
                        DependencySite(part.virtualFile, surface.indexOf("materials"), "materials".length),
                        DependencySite(inner.virtualFile, nested.indexOf("materials"), "materials.slang".length),
                    ),
                    ShaderDependencies.directImporters(entry).toSet(),
                )
                assertEquals(
                    setOf(entry.virtualFile, part.virtualFile, inner.virtualFile, client),
                    ShaderDependencies.affectedFiles(base),
                )
                assertTrue(ShaderDependencies.directImporters(files.getValue("unused.slang")).isEmpty())
                assertTrue(ShaderDependencies.directImporters(files.getValue("other/entry.slang")).isEmpty())
            }
        }
    }

    @Test
    fun resolvesRelativeAndConfiguredPathsWithoutLinkingSameNamedFiles() {
        val body = """
            import lighting.render_core;
            #include "common.slangh"
            #include <common.slangh>
        """.trimIndent()
        withProject(
            "main/use.slang" to body,
            "main/common.slangh" to "",
            "a/lighting/render-core.slang" to "module render_core;",
            "b/lighting/render-core.slang" to "module render_core;",
            "a/common.slangh" to "",
            "b/common.slangh" to "",
        ) { files ->
            val settings = ProjectSettings.getInstance(project)
            fun search(vararg roots: String) {
                settings.setState(settings.state.copy(
                    additionalIncludePaths = roots.mapTo(mutableListOf()) { "$tempDirPath/$it" },
                    enableSearchingSubDirectoriesOfWorkspace = false,
                ))
            }
            fun assertSites(name: String, vararg operands: String) = runReadActionBlocking {
                val sites = operands.map {
                    DependencySite(files.getValue("main/use.slang").virtualFile, body.indexOf(it), it.trimEnd('"', '>').length)
                }
                assertEquals(sites, ShaderDependencies.directImporters(files.getValue(name)), name)
            }
            assertSites("a/lighting/render-core.slang")
            assertSites("b/lighting/render-core.slang")
            search("a", "b")
            assertSites("a/lighting/render-core.slang", "lighting.render_core")
            assertSites("b/lighting/render-core.slang")
            assertSites("main/common.slangh", "common.slangh\"")
            assertSites("a/common.slangh", "common.slangh>")
            assertSites("b/common.slangh")
            search("b", "a")
            assertSites("a/lighting/render-core.slang")
            assertSites("b/lighting/render-core.slang", "lighting.render_core")
            assertSites("b/common.slangh", "common.slangh>")
        }
    }

    @Test
    fun reevaluatesNestedBranchesWhenSettingsOrAnIncludedDefinitionChange() {
        val body = """
            #include "config.slangh"
            #if defined(MODE) && MODE == 2
                #if ENABLE
                import active;
                #else
                import disabled;
                #endif
            #else
            #include "fallback.slangh"
            #endif
        """.trimIndent()
        withProject(
            "use.slang" to body,
            "config.slangh" to "#define VALUE (1)\n#define ENABLE VALUE // selected",
            "active.slang" to "",
            "disabled.slang" to "",
            "fallback.slangh" to "",
        ) { files ->
            fun assertSelected(expected: String) = runReadActionBlocking {
                val selected = listOf("active.slang", "disabled.slang", "fallback.slangh").filter {
                    ShaderDependencies.directImporters(files.getValue(it)).isNotEmpty()
                }
                assertEquals(listOf(expected), selected)
            }
            assertSelected("fallback.slangh")
            val settings = ProjectSettings.getInstance(project)
            settings.setState(settings.state.copy(predefinedMacros = mutableListOf("MODE=2")))
            assertSelected("active.slang")
            edit(files.getValue("config.slangh"), "#define ENABLE 0")
            assertSelected("disabled.slang")
        }
    }

    @Test
    fun skipsAmbiguousWorkspaceMatchesAndUnsupportedConditionsButKeepsLaterImports() {
        val source = """
            import shared;
            #if BUILD_FEATURE(2)
            import first;
            #else
            import second;
            #endif
            import last;
        """.trimIndent()
        withProject(
            "src/main.slang" to source,
            "one/shared.slang" to "",
            "two/shared.slang" to "",
            "first.slang" to "",
            "second.slang" to "",
            "last.slang" to "",
        ) { files ->
            runReadActionBlocking {
                val matches = files.filterValues { ShaderDependencies.directImporters(it).isNotEmpty() }
                assertEquals(setOf("last.slang"), matches.keys)
            }
        }
    }

    @Test
    fun uncertainIncludesAndTheirMacroEffectsAreCandidatesOnly() {
        val body = """
            #define ENABLE 1
            #if BUILD_FEATURE(2)
            #include "flags.slangh"
            #if 0
            import never;
            #endif
            #elif 1
            import alternate;
            #else
            import never;
            #endif
            #if ENABLE
            import enabled;
            #else
            import disabled;
            #endif
            #ifdef FROM_HEADER
            import optional;
            #endif
            import always;
        """.trimIndent()
        withProject(
            "main.slang" to body,
            "client.slang" to "import main;",
            "flags.slangh" to "#undef ENABLE\n#define FROM_HEADER 1",
            "alternate.slang" to "",
            "never.slang" to "",
            "enabled.slang" to "",
            "disabled.slang" to "",
            "optional.slang" to "",
            "always.slang" to "",
        ) { files ->
            runReadActionBlocking {
                val main = files.getValue("main.slang").virtualFile
                val consumers = setOf(main, files.getValue("client.slang").virtualFile)
                val candidates = listOf("flags.slangh", "alternate.slang", "enabled.slang", "disabled.slang", "optional.slang")
                for (name in candidates) {
                    val target = files.getValue(name)
                    assertEquals(consumers, ShaderDependencies.affectedFiles(target), name)
                    assertTrue(ShaderDependencies.directImporters(target).isEmpty(), name)
                    assertTrue(ShaderDependencies.verifiedFiles(target).isEmpty(), name)
                }
                assertTrue(ShaderDependencies.affectedFiles(files.getValue("never.slang")).isEmpty())
                assertEquals(consumers, ShaderDependencies.verifiedFiles(files.getValue("always.slang")))
            }
        }
    }

    @Test
    fun uncertainModuleOwnershipCannotVerifyAnImplicitModuleOrItsParts() {
        val primary = """
            #if SELECT_MODULE()
            module explicitName;
            #endif
            __include implicitPart;
            __include namedPart;
        """.trimIndent()
        withProject(
            "primary.slang" to primary,
            "implicitPart.slang" to "implementing primary;",
            "namedPart.slang" to "implementing explicitName;",
        ) { files ->
            runReadActionBlocking {
                val root = files.getValue("primary.slang")
                assertTrue(ShaderDependencies.directImporters(root).isEmpty())
                assertTrue(ShaderDependencies.verifiedFiles(root).isEmpty())
                assertEquals(
                    setOf(files.getValue("implicitPart.slang").virtualFile, files.getValue("namedPart.slang").virtualFile),
                    ShaderDependencies.affectedFiles(root),
                )
            }
        }
    }

    @Test
    fun incompleteHeadersPreserveEarlierGuardsAndLaterExplicitDefinitions() {
        val body = """
            #define BEFORE 1
            #if BEFORE
            import early;
            #endif
            #include "missing.slangh"
            #if BEFORE
            import possible;
            #elif !defined(FLAG)
            import fallback;
            #endif
            #define AFTER 1
            #undef FLAG
            #if AFTER && !defined(FLAG)
            import restored;
            #else
            import skipped;
            #endif
        """.trimIndent()
        withProject("main.slang" to body) { files ->
            runReadActionBlocking {
                val file = files.getValue("main.slang").virtualFile
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                val branches = DependencyBranches(settings.predefinedMacros, DependencyPaths(project, settings))
                fun state(name: String) = branches.state(file, body.indexOf(name))
                assertEquals(BranchState.ACTIVE, state("early"))
                assertEquals(BranchState.UNKNOWN, state("possible"))
                assertEquals(BranchState.UNKNOWN, state("fallback"))
                assertEquals(BranchState.ACTIVE, state("restored"))
                assertEquals(BranchState.INACTIVE, state("skipped"))
            }
        }
    }

    @Test
    fun distinguishesMacroPresenceFromNumericValuesAndLeavesCompilerSpecificGuardsOpen() {
        val guards = mapOf(
            "ifdef FLAG" to BranchState.ACTIVE,
            "if FLAG" to BranchState.UNKNOWN,
            "if defined(EMPTY)" to BranchState.ACTIVE,
            "if EMPTY" to BranchState.UNKNOWN,
            "if defined(__HLSL__)" to BranchState.UNKNOWN,
            "ifndef __SLANG_COMPILER__" to BranchState.UNKNOWN,
            "if __UNMODELED__" to BranchState.UNKNOWN,
            "if __CONFIGURED__ == 3" to BranchState.ACTIVE,
            "if defined(__REMOVED__)" to BranchState.INACTIVE,
            "if defined(MISSING)" to BranchState.INACTIVE,
            "if 010 == 8" to BranchState.UNKNOWN,
            "if 010 == 10" to BranchState.UNKNOWN,
            "if 007 == 7" to BranchState.ACTIVE,
            "if 09" to BranchState.UNKNOWN,
            "if 0xffffffffu > 0" to BranchState.UNKNOWN,
            "if 1u << 31" to BranchState.UNKNOWN,
            "if 1 >> 32" to BranchState.UNKNOWN,
            "if -(~0x7fffffff) > 0" to BranchState.UNKNOWN,
            "if 1uu" to BranchState.UNKNOWN,
            "if (1u << 3) >= 8 && 2 != 4 || 0" to BranchState.ACTIVE,
        )
        val body = buildString {
            appendLine("#undef __REMOVED__")
            for ((index, guard) in guards.keys.withIndex()) {
                appendLine("#$guard")
                appendLine("import yes$index;")
                appendLine("#else")
                appendLine("import no$index;")
                appendLine("#endif")
            }
        }
        withProject("main.slang" to body) { files ->
            runReadActionBlocking {
                val file = files.getValue("main.slang").virtualFile
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                val macros = listOf("FLAG", "EMPTY=", "__CONFIGURED__=3")
                val branches = DependencyBranches(macros, DependencyPaths(project, settings))
                guards.entries.forEachIndexed { index, (guard, expected) ->
                    val opposite = when (expected) {
                        BranchState.ACTIVE -> BranchState.INACTIVE
                        BranchState.INACTIVE -> BranchState.ACTIVE
                        BranchState.UNKNOWN -> BranchState.UNKNOWN
                    }
                    assertEquals(expected, branches.state(file, body.indexOf("yes$index;")), guard)
                    assertEquals(opposite, branches.state(file, body.indexOf("no$index;")), guard)
                }
            }
        }
    }

    @Test
    fun eachConfigurationResolvesItsOwnSearchPathsAndBitwiseGuardsAcrossTheWalk() {
        val body = """
            #define FEATURE (1u << 2)
            #if defined(FEATURE) && (MASK & FEATURE) && ((MASK >> 1) | 1) == 3
            #include <flags.slangh>
            #endif
        """.trimIndent()
        withProject(
            "a/flags.slangh" to "",
            "b/flags.slangh" to "",
            "middle.slang" to body,
            "client.slang" to "#if ((MASK ^ 4) & ~1) == 0\nimport middle;\n#endif",
        ) { files ->
            runReadActionBlocking {
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                val middle = files.getValue("middle.slang").virtualFile
                val client = files.getValue("client.slang").virtualFile
                val branches = DependencyBranches(listOf("MASK=5"), DependencyPaths(project, settings))
                assertEquals(BranchState.ACTIVE, branches.state(middle, body.indexOf("flags.slangh")))

                fun affected(root: String, mask: String) = ShaderDependencies.affectedFiles(
                    files.getValue("a/flags.slangh"),
                    settings.copy(
                        additionalIncludePaths = listOf("$tempDirPath/$root"),
                        predefinedMacros = listOf("MASK=$mask"),
                        enableSearchingSubDirectoriesOfWorkspace = false,
                    ),
                )
                assertEquals(setOf(middle, client), affected("a", "0x5u"))
                assertTrue(affected("b", "0x5u").isEmpty())
                assertTrue(affected("a", "1").isEmpty())
                assertEquals(setOf(middle), affected("a", "6"))
                assertTrue(ShaderDependencies.affectedFiles(files.getValue("a/flags.slangh")).isEmpty())
            }
        }
    }

    @Test
    fun uncommittedChangesReplaceSavedPostingsAndWorkspaceChangesRetargetThem() {
        withProject(
            "src/use.slang" to "import before;",
            "lib/before.slang" to "",
            "lib/after.slang" to "",
        ) { files ->
            val before = files.getValue("lib/before.slang")
            val after = files.getValue("lib/after.slang")
            val source = files.getValue("src/use.slang")
            fun checkTarget(target: PsiFile, offset: Int?) = runReadActionBlocking {
                val expected = listOfNotNull(offset?.let {
                    DependencySite(source.virtualFile, it, target.virtualFile.nameWithoutExtension.length)
                })
                assertEquals(expected, ShaderDependencies.directImporters(target))
            }
            checkTarget(before, 7)
            checkTarget(after, null)
            edit(source, "\nimport after;")
            checkTarget(before, null)
            checkTarget(after, 8)
            lateinit var shadow: PsiFile
            runInEdtAndWait { shadow = addFileToProject("src/after.slang", "") }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            checkTarget(after, null)
            checkTarget(shadow, 8)
            runInEdtAndWait { runWriteAction { shadow.virtualFile.delete(this) } }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            checkTarget(after, 8)
        }
    }

    private fun edit(file: PsiFile, text: String) = runInEdtAndWait {
        val documents = FileDocumentManager.getInstance()
        val document = checkNotNull(documents.getDocument(file.virtualFile))
        WriteCommandAction.runWriteCommandAction(file.project) { document.replaceString(0, document.textLength, text) }
        assertTrue(documents.isDocumentUnsaved(document))
    }

    private fun withProject(
        vararg sources: Pair<String, String>,
        test: CodeInsightTestFixture.(Map<String, PsiFile>) -> Unit,
    ) {
        val fixture = NativeServerSupport.isolatedFixture("ShaderDependencies")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var files: Map<String, PsiFile>
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                files = sources.associate { (name, text) -> name to fixture.addFileToProject(name, text) }
            }
            IndexingTestUtil.waitUntilIndexesAreReady(fixture.project)
            fixture.test(files)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
