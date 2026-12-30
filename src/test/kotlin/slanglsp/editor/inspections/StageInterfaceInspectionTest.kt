package slanglsp.editor.inspections

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionEP
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.runtime.CaptureHistory
import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.RuntimeSource
import slanglsp.gpu.runtime.ShaderSource
import slanglsp.gpu.runtime.ShaderWorkspace
import slanglsp.gpu.runtime.runtimeFragment
import slanglsp.gpu.runtime.stageCapture
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature

@Tag("gpu")
@Tag("platform")
internal class StageInterfaceInspectionTest {
    @Test
    fun showsRecordedEvidenceOnlyWhileBothEntriesAreCurrent() {
        val fixture = NativeServerSupport.isolatedFixture("StageInterface")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val tool = LocalInspectionEP.LOCAL_INSPECTION.extensionList.single {
                    it.shortName == "SlangStageInterface"
                }.instantiateTool() as StageInterfaceInspection
                val vs = """[shader("vertex")] float2 emitUV() : TEXCOORD0 { return 0; }"""
                val fs = """[shader("fragment")] float4 shade(float3 uv : TEXCOORD0) : SV_Target { return 0; }"""
                val vertex = fixture.addFileToProject("vertex.slang", vs).virtualFile
                val file = fixture.configureByText("fragment.slang", fs)
                val pixel = file.virtualFile
                val vertexSource = RuntimeSource(vertex, ShaderSource(vertex.path, vs))
                val pixelSource = RuntimeSource(pixel, ShaderSource(pixel.path, fs))
                val uv = Signature(slot = 3, type = "Float", system = "Undefined", components = 2)
                val history = CaptureHistory(stageCapture(
                    ShaderModule(
                        stage = "Vertex", entry = "emitUV", encoding = "SPIRV", outputs = listOf(uv),
                        sources = listOf(DebugSource(vertex.path, vertexSource.source.digest)),
                    ),
                    ShaderModule(
                        stage = "Pixel", entry = "shade", encoding = "SPIRV", inputs = listOf(uv.copy(components = 3)),
                        sources = listOf(DebugSource(pixel.path, pixelSource.source.digest)),
                    ),
                ))
                fun project(
                    previous: RuntimeFragment? = null,
                    v: RuntimeSource = vertexSource,
                    f: RuntimeSource = pixelSource,
                ): RuntimeFragment {
                    val sources = mapOf(vertex.path to v, pixel.path to f)
                    val workspace = ShaderWorkspace(emptyMap(), "config", prepared = sources.values.map { it.source })
                    val versions = ResourceVersions(history, workspace, "config", previous?.versions)
                    return runtimeFragment("draw.rdc", 0, versions, sources, previous = previous)
                }
                fun inspect(fragment: RuntimeFragment) = ProblemsHolder(
                    InspectionManager.getInstance(file.project), file, true,
                ).also { tool.inspect(it, RuntimeSnapshot(mapOf("draw.rdc" to fragment))) }.resultsArray

                val current = project()
                val problem = inspect(current).single()
                assertEquals(fs.indexOf("shade("), problem.psiElement.textOffset)
                assertEquals(
                    message("gpu.stage.interface.problem", "draw.rdc", "19", "3", "shade", "float3", "emitUV", "float2"),
                    problem.descriptionTemplate,
                )
                val stale = project(current, v = RuntimeSource(vertex, ShaderSource(vertex.path, "$vs ")))
                assertEquals(setOf("v"), stale.versions.changedShaders(current.versions))
                assertTrue(inspect(stale).isEmpty())
                val snapshot = RuntimeSnapshot(mapOf("draw.rdc" to current))
                assertTrue(pixel.path in snapshot.changedFiles(mapOf("draw.rdc" to stale)))
                val stalePixel = project(current, f = RuntimeSource(pixel, ShaderSource(pixel.path, "$fs ")))
                assertTrue(inspect(stalePixel).isEmpty())
                assertEquals(1, inspect(project(stale)).size)
                fixture.editor.caretModel.moveToOffset(fs.length)
                fixture.type(' ')
                assertTrue(inspect(current).isEmpty())
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
