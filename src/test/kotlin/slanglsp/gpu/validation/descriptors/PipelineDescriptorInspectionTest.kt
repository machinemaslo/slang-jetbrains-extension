package slanglsp.gpu.validation.descriptors

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionEP
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiFile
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
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

@Tag("gpu")
@Tag("platform")
internal class PipelineDescriptorInspectionTest {
    @Test
    fun reportsOnlyCurrentDeclarationsWithUnambiguousEvidenceInOneDraw() {
        val fixture = NativeServerSupport.isolatedFixture("PipelineDescriptor")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val tool = LocalInspectionEP.LOCAL_INSPECTION.extensionList.single {
                    it.shortName == "SlangPipelineDescriptor"
                }.instantiateTool() as PipelineDescriptorInspection
                val vs = """
                    [[vk::binding(3, 2)]] StructuredBuffer<float4> positions;
                    [shader("vertex")] float4 emit() : SV_Position { return positions[0]; }
                """.trimIndent()
                val fs = """
                    [[vk::binding(3, 2)]] Texture2D<float4> albedo;
                    [shader("fragment")] float4 shade() : SV_Target { return albedo.Load(int3(0)); }
                """.trimIndent()
                val vertex = fixture.addFileToProject("vertex.slang", vs)
                val pixel = fixture.configureByText("pixel.slang", fs)
                val v = vertex.virtualFile.path
                val p = pixel.virtualFile.path
                val vertexSource = RuntimeSource(vertex.virtualFile, ShaderSource(v, vs))
                val pixelSource = RuntimeSource(pixel.virtualFile, ShaderSource(p, fs))
                val buffer = Binding("read", "positions", 2, 3, resourceKind = "Buffer")
                val texture = Binding("read", "albedo", 2, 3, resourceKind = "Texture")
                val vertexShader = ShaderModule(
                    encoding = "SPIRV", stage = "Vertex", entry = "emit", bindings = listOf(buffer),
                    sources = listOf(DebugSource(v, vertexSource.source.digest)),
                )
                val pixelShader = ShaderModule(
                    encoding = "SPIRV", stage = "Pixel", entry = "shade", bindings = listOf(texture),
                    sources = listOf(DebugSource(p, pixelSource.source.digest)),
                )
                val read = ResourceAccess("r", AccessMode.READ, "VS_Resource", shader = "v", space = 2, slot = 3)
                val sample = read.copy(shader = "p", evidence = "PS_Resource")
                val draw = FrameEvent(
                    12, listOf("Drawcall"), listOf(read, sample), listOf("v", "p"), pipeline = "pipe",
                )
                val frame = FrameAnalysis(
                    shaders = mapOf("v" to vertexShader, "p" to pixelShader),
                    events = listOf(draw, draw.copy(id = 14)),
                    resources = listOf(GpuResource("r", "Texture")),
                )
                val capture = CaptureMetadata(
                    CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "digest", null, null, null, null, false,
                    null, null, 2, 0, setOf("Vertex", "Pixel"), true, frame,
                )
                val history = CaptureHistory(capture)
                fun project(
                    recording: CaptureHistory = history,
                    source: RuntimeSource = vertexSource,
                    previous: RuntimeFragment? = null,
                ): RuntimeSnapshot {
                    val sources = mapOf(v to source, p to pixelSource)
                    val workspace = ShaderWorkspace(emptyMap(), "config", prepared = sources.values.map { it.source })
                    val versions = ResourceVersions(recording, workspace, "config", previous?.versions)
                    val fragment = runtimeFragment("test.rdc", 0, versions, sources, previous = previous)
                    return RuntimeSnapshot(mapOf("test.rdc" to fragment))
                }
                fun inspect(snapshot: RuntimeSnapshot, file: PsiFile = pixel, onTheFly: Boolean = false) =
                    ProblemsHolder(InspectionManager.getInstance(file.project), file, onTheFly).also {
                        tool.inspect(it, snapshot)
                    }.resultsArray

                val current = project()
                val problem = inspect(current).single()
                assertEquals(fs.indexOf("albedo"), problem.psiElement.textOffset)
                assertEquals(vs.indexOf("positions"), inspect(current, vertex, true).single().psiElement.textOffset)
                assertEquals(
                    message("gpu.pipeline.descriptor.problem", "test.rdc", "12", "pipe", "2", "3",
                        "fragment", "albedo", "vertex", "positions"),
                    problem.descriptionTemplate,
                )
                val stale = project(
                    source = RuntimeSource(vertex.virtualFile, ShaderSource(v, "$vs ")),
                    previous = current.fragments.getValue("test.rdc"),
                )
                assertTrue(inspect(stale).isEmpty())
                assertEquals(1, inspect(project(previous = stale.fragments.getValue("test.rdc"))).size)
                fun quiet(metadata: CaptureMetadata) {
                    assertTrue(inspect(project(CaptureHistory(metadata))).isEmpty())
                }
                quiet(capture.copy(header = capture.header.copy(api = "D3D12")))
                quiet(capture.copy(degraded = true))
                quiet(capture.copy(analysis = frame.copy(events = listOf(
                    draw.copy(accesses = listOf(read)), draw.copy(id = 13, accesses = listOf(sample)),
                ))))
                for (event in listOf(
                    draw.copy(pipeline = ""), draw.copy(shaders = listOf("p")), draw.copy(bindingCoverage = "limited"),
                    draw.copy(accesses = listOf(read.copy(evidence = "All_Resource"), sample)),
                    draw.copy(accesses = listOf(read.copy(evidence = "PS_Resource"), sample)),
                    draw.copy(accesses = listOf(read.copy(resource = "another"), sample)),
                    draw.copy(accesses = listOf(read, read, sample)),
                )) {
                    quiet(capture.copy(analysis = frame.copy(events = listOf(event))))
                }
                for (bindings in listOf(
                    listOf(buffer.copy(count = 0)), listOf(buffer.copy(count = 2)), listOf(buffer.copy(resourceKind = "")),
                    listOf(buffer.copy(resourceKind = "Texture")), listOf(buffer, buffer.copy(kind = "storage")),
                )) {
                    val shaders = frame.shaders + ("v" to vertexShader.copy(bindings = bindings))
                    quiet(capture.copy(analysis = frame.copy(shaders = shaders)))
                }
                fixture.editor.caretModel.moveToOffset(fs.length)
                fixture.type(' ')
                assertTrue(inspect(current).isEmpty())
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
