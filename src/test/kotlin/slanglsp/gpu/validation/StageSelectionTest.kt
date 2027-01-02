package slanglsp.gpu.validation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.validation.ShaderValidation
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.documentation.HoverDefinition
import slanglsp.editor.documentation.withLayout
import slanglsp.settings.project.ProjectSettings

internal class StageSelectionTest {
    @Test
    @Timeout(60)
    fun comparesOnlySelectedCurrentArtifactsWithoutHostFiles() {
        val fixture = NativeServerSupport.isolatedFixture("SelectedStages")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var vertex: ShaderTarget
            lateinit var fragment: ShaderTarget
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fun stage(name: String, text: String): ShaderTarget {
                        val file = fixture.addFileToProject("$name.slang", text).virtualFile
                        return ShaderTarget(file, "main", name, text.indexOf("main"))
                    }
                    vertex = stage("vertex", """
                        struct Point { float4 position; };
                        StructuredBuffer<Point> points;
                        struct Out { float4 position : SV_Position; float2 uv : TEXCOORD0; };
                        [shader("vertex")] Out main() { return {points[0].position, float2(0,1)}; }
                    """.trimIndent())
                    fragment = stage("fragment", """
                        struct Tile { float scale; float weight; };
                        StructuredBuffer<Tile> tiles;
                        [shader("fragment")] float4 main(float3 uv : TEXCOORD0) : SV_Target { return float4(uv,tiles[0].weight); }
                    """.trimIndent())
                    fixture.tempDirPath
                }
                val settings = ProjectSettings.getInstance(project)
                val state = settings.state
                settings.setState(state.copy(shaderBuilds = state.shaderBuilds.copy(validation = ValidationMode.OFF)))
            }
            val compiler = project.service<ShaderCompiler>()
            val validation = project.service<ShaderValidation>()
            for (target in listOf(vertex, fragment)) {
                val request = validation.beginExplicit(target, ShaderVariant())
                val result = runBlocking(Dispatchers.IO) { compiler.compile(target, ShaderVariant(), validation = true) }
                assertTrue(result.success, result.log)
                assertNotNull(result.shaderInterface)
                validation.finishExplicit(request, result)
            }
            fun strides() = runReadActionBlocking {
                val shader = checkNotNull(PsiManager.getInstance(project).findFile(fragment.file))
                val target = checkNotNull(shader.findElementAt(shader.text.indexOf("tiles")))
                HoverDefinition("StructuredBuffer<Tile> tiles").withLayout(target).details.map { it.value }
            }
            val builds = validation.results()
            validation.toggleStage(vertex)
            assertEquals(listOf("8"), strides())
            validation.toggleStage(fragment)
            val conflict = checkNotNull(NativeServerSupport.awaitResult {
                validation.diagnostics(fragment.file).singleOrNull()?.first?.message
            })
            assertTrue("float2" in conflict && "float3" in conflict, conflict)
            assertEquals(listOf("8", "16"), strides())
            validation.toggleStage(vertex.copy(offset = 0))
            assertNotNull(NativeServerSupport.awaitResult {
                true.takeIf { validation.diagnostics(fragment.file).isEmpty() }
            })
            assertEquals(listOf("8"), strides())
            assertEquals(builds, validation.results())
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    checkNotNull(FileDocumentManager.getInstance().getDocument(fragment.file)).insertString(0, "\n")
                }
            }
            assertTrue(strides().isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
