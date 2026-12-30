package slanglsp.build

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.service
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.settings.project.ProjectSettings

internal class VariantResolutionTest {
    @Test
    fun resolvesEachHeaderAndEntryWithTheRequestedVariantWithoutSwitchingTheEditor() = runBlocking(Dispatchers.IO) {
        val fixture = NativeServerSupport.isolatedFixture("VariantResolution")
        lateinit var debugHeader: PsiFile
        lateinit var releaseHeader: PsiFile
        lateinit var source: PsiFile
        val body = """
            #include "options.slangh"
            #if QUALITY & 2
            [shader("compute")] [numthreads(1,1,1)] void high() { brokenRelease(); }
            #else
            [shader("compute")] [numthreads(1,1,1)] void low() {}
            #endif
        """.trimIndent()
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    debugHeader = fixture.addFileToProject("debug/options.slangh", "#define QUALITY 1\n")
                    releaseHeader = fixture.addFileToProject("release/options.slangh", "#define QUALITY 2\n")
                    source = fixture.addFileToProject("src/render.slang", body)
                    fixture.tempDirPath
                }
            }
            val debug = ShaderVariant("Debug", includePaths = listOf(debugHeader.virtualFile.parent.path))
            val release = ShaderVariant("Release", includePaths = listOf(releaseHeader.virtualFile.parent.path))
            val options = BuildOptions(listOf(debug, release), debug.name, ValidationMode.OFF)
            val settings = ProjectSettings.getInstance(project)
            runInEdtAndWait {
                settings.setState(settings.state.copy(enableSearchingSubDirectoriesOfWorkspace = false, shaderBuilds = options))
            }
            suspend fun affected(header: PsiFile, variant: ShaderVariant) = smartReadAction(project) {
                ShaderTargets.builds(project, ShaderTargets.affected(header, variant), variant)
            }

            val low = affected(debugHeader, debug).single()
            val high = affected(releaseHeader, release).single()
            assertEquals("low", low.entry)
            assertEquals("high", high.entry)
            assertTrue(affected(debugHeader, release).isEmpty())
            assertTrue(affected(releaseHeader, debug).isEmpty())
            val compiler = project.service<ShaderCompiler>()
            val valid = compiler.compile(low, debug, validation = true)
            assertTrue(valid.success, valid.log)
            val invalid = compiler.compile(high, release, validation = true)
            assertFalse(invalid.success)
            assertTrue(invalid.diagnostics.any { it.file == source.virtualFile && "brokenRelease" in it.message }, invalid.log)
            assertTrue(affected(releaseHeader, debug).isEmpty())
            assertEquals(options, settings.state.shaderBuilds)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun unknownDoesNotBecomeAConfirmedOrDuplicateBuild() {
        val first = ShaderTarget(LightVirtualFile("stage.slang"), "main", "compute", 10)
        val second = first.copy(offset = 40)
        val other = first.copy(entry = "other")
        val selection = TargetSelection(listOf(first), listOf(second, other, other))
        assertEquals(listOf(first), selection.active)
        assertEquals(listOf(first), selection.builds)
        assertEquals(listOf(other), selection.unresolved)
    }
}
