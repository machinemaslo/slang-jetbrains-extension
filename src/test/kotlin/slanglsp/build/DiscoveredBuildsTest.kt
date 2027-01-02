package slanglsp.build

import com.google.gson.Gson
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.indexing.FindSymbolParameters
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.shaders.ShaderNavigationItem
import slanglsp.editor.navigation.shaders.ShaderSymbolContributor
import slanglsp.settings.project.ProjectSettings

internal class DiscoveredBuildsTest {
    @Test
    fun discoversOnlyUniqueProjectDefinitionsAndTracksTrustMetadataAndRenames() {
        val fixture = NativeServerSupport.isolatedFixture("DiscoveredBuilds")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val text = """
                module scene;
                // main()
                float4 main() : SV_Target { return 0; }
                void caller() { main(); }
                struct Other { void method() {} }
                void prototype();
                void overloaded(int a) {}
                void overloaded(float a) {}
                void ambiguous() {}
                void unsupported() {}
            """.trimIndent()
            val cli = "slangc scene.slang -stage pixel -target spirv -profile spirv_1_5 " +
                "-DLEVEL=1 -g1 -matrix-layout-column-major -emit-spirv-directly -o scene.spv -entry"
            fun row(command: String) = mapOf("directory" to fixture.tempDirPath, "file" to "scene.slang", "command" to command)
            lateinit var source: PsiFile
            lateinit var other: PsiFile
            lateinit var ninja: PsiFile
            runInEdtAndWait {
                NativeServerSupport.disable(project)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("scene.slang", text)
                other = fixture.addFileToProject("other/scene.slang", text)
                val rows = buildList {
                    for (name in listOf("main", "method", "prototype", "overloaded", "ambiguous", "unsupported")) {
                        add(row("$cli $name"))
                    }
                    add(row("$cli ambiguous -O2"))
                    add(row("$cli unsupported @response"))
                }
                fixture.addFileToProject("compile_commands.json", Gson().toJson(rows))
                ninja = fixture.addFileToProject("build.ninja", """
                    |  COMMAND = cd "${fixture.tempDirPath}" && $cli main
                    |  COMMAND = cd "${fixture.tempDirPath}" && ${cli.replace("scene.slang", "late.slang")} main
                """.trimMargin())
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            fun targets(file: PsiFile) = runReadActionBlocking { discoveredTargets(file) }
            fun awaitSources(count: Int) = runBlocking {
                withTimeout(15.seconds) {
                    discoveryChanges(project).first { discoveredSources(project).size == count }
                }
            }
            assertTrue(targets(source).isEmpty())
            runInEdtAndWait { NativeServerSupport.enable(project) }
            awaitSources(1)
            val target = targets(source).single()
            assertEquals(ShaderTarget(source.virtualFile, "main", "fragment", text.indexOf("main() :")), target)
            assertTrue(targets(other).isEmpty())
            val recipe = checkNotNull(discoveredVariant(project, target))
            assertEquals(listOf("LEVEL=1"), recipe.defines)
            assertEquals(MatrixLayout.COLUMN_MAJOR, recipe.matrixLayout)
            assertEquals("-g1", recipe.debugInfo)
            assertTrue(recipe.emitSpirvDirectly)
            assertNull(discoveredVariant(project, target.copy(file = other.virtualFile)))
            val parameters = FindSymbolParameters.wrap("pixel", GlobalSearchScope.projectScope(project))
            val hits = buildList {
                ShaderSymbolContributor().processElementsWithName("pixel", { add(it as ShaderNavigationItem) }, parameters)
            }
            assertTrue("scene.slang" in hits.single().presentableText)
            assertEquals(target.offset, hits.single().symbol.offset)
            assertEquals("scene", hits.single().symbol.module)

            runInEdtAndWait { fixture.addFileToProject("late.slang", text) }
            awaitSources(2)
            assertEquals(setOf(recipe), discoveredVariants(project))
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { source.virtualFile.rename(this, "moved.slang") }
            }
            awaitSources(1)
            assertTrue(targets(source).isEmpty())
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { ninja.virtualFile.delete(this) }
            }
            awaitSources(0)
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { source.virtualFile.rename(this, "scene.slang") }
            }
            awaitSources(1)
            val settings = ProjectSettings.getInstance(project)
            val release = ShaderVariant("Release", defines = listOf("LEVEL=3"), includePaths = listOf("release"))
            settings.setState(settings.state.copy(shaderBuilds = BuildOptions(listOf(ShaderVariant(), release), release.name)))
            assertEquals(recipe, effectiveVariant(project, target, ShaderVariant()))
            assertEquals(recipe.copy(maxGroupX = 64), effectiveVariant(project, target, ShaderVariant(maxGroupX = 64)))
            assertEquals(release, effectiveVariant(project, target, release))
            settings.setState(settings.state.copy(predefinedMacros = mutableListOf("LEVEL=2")))
            assertNull(discoveredVariant(project, target))
            settings.setState(settings.state.copy(predefinedMacros = mutableListOf(), additionalIncludePaths = mutableListOf("custom")))
            assertTrue(discoveredVariants(project).isEmpty())
            runInEdtAndWait { NativeServerSupport.disable(project) }
            assertTrue(targets(source).isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
