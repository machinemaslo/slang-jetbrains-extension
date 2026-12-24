package slanglsp.gpu.runtime

import slanglsp.analysis.sourceDigest
import com.intellij.testFramework.LightVirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.editor.rendergraph.GraphCode
import slanglsp.editor.rendergraph.eventJump
import slanglsp.gpu.connections.shaderFacts
import slanglsp.mcp.GpuQuery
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
internal class ShaderResolutionTest {
    private val input = Binding("read", "input", 1, 2, count = 2, offsets = mapOf("a" to 0L))
    private val storage = Binding("storage", "output", 1, 2, offsets = mapOf("b" to 4L))
    private val uniform = Binding("constant", "params", 1, 2, offsets = mapOf("c" to 8L))
    private val shader = ShaderModule(stage = "Pixel", bindings = listOf(input, storage, uniform))
    private val read = ResourceAccess(
        "buffer", AccessMode.READ, "PS_Resource", shader = "p", slot = 2, space = 1, groupIndex = 5, portIndex = 0,
    )

    @Test
    fun sourceAndReflectionResolveTheSameDeclarationAndRejectConflicts() {
        val text = """
            [[vk::binding(2, 1)]] Texture2D<float4> input;
            [shader("fragment")] float4 shade() : SV_Target { return input.Load(int3(0)); }
        """.trimIndent()
        val module = shader.copy(entry = "shade", bindings = listOf(input.copy(count = 1)))
        fun endpoint(code: String): RuntimeSource {
            val file = LightVirtualFile("test.slang", code)
            return RuntimeSource(file, ShaderSource(file.path, code))
        }
        val current = endpoint(text)
        assertEquals(shaderFacts(text).single(), current.endpoint(module, read)?.fact)
        assertTrue(current.source.reflects(module))
        for (invalid in listOf(
            text.replace("2, 1", "3, 1"),
            "$text\n[[vk::binding(2, 1)]] Texture2D<float4> other;",
            "$text\n[[vk::binding(3, 1)]] Texture2D<float4> input;",
        )) {
            val candidate = endpoint(invalid)
            assertFalse(candidate.source.reflects(module))
            assertEquals(null, candidate.endpoint(module, read))
        }
    }

    @Test
    fun layoutQueriesUseTheReflectedRegisterClassEvenForReadOnlyStorage() {
        val accesses = listOf(read, read.copy(evidence = "PS_RWResource"), read.copy(evidence = "PS_Constants"))
        val fragment = fragment(accesses)
        val items = GpuQuery(fragment, true).layouts("buffer").getValue("items") as List<*>
        assertEquals(listOf(input, storage, uniform), items.map { (it as Map<*, *>)["binding"] })
        assertEquals(storage, shader.binding(read.copy(evidence = "Unbound", store = "MODIFY")))
        assertEquals(null, shader.binding(read.copy(evidence = "ColorTarget")))
        assertEquals(null, shader.binding(read.copy(space = 0)))
        assertTrue(fragment.byResource === fragment.versions.byResource)
    }

    @Test
    fun ambiguousBindingsAndUnknownExtentsCannotProveARead() {
        assertTrue(shader.supports(read.copy(element = 1)))
        assertEquals(null, shader.binding(read.copy(element = 2)))
        assertEquals(null, shader.binding(read.copy(element = -1)))
        assertFalse(shader.supports(read.copy(evidence = "All_Resource")))
        assertFalse(shader.supports(read.copy(evidence = "CS_Resource")))
        val ambiguous = shader.copy(bindings = listOf(input, input.copy(count = 1)))
        assertEquals(null, ambiguous.binding(read.copy(element = 1)))
        val unknown = shader.copy(bindings = listOf(input.copy(count = 0)))
        assertEquals("input", unknown.binding(read)?.name)
        assertFalse(unknown.supports(read))
    }

    @Test
    fun eventNavigationAndGraphCodePreferTheLastVerifiedSourceEntry() {
        val current = fragment()
        val jump = checkNotNull(current.eventJump(5))
        val line = checkNotNull(GraphCode(current).entry("p"))
        assertEquals(line.jump?.path, jump.path)
        assertEquals(line.jump?.offset, jump.offset)
        assertTrue("shade" in jump.label)
        assertEquals(null, current.eventJump(99))

        val changed = fragment(stalePixel = true)
        assertEquals(null, GraphCode(changed).entry("p"))
        assertEquals(changed.entries.getValue("v").path, changed.eventJump(5)?.path)
    }

    private fun fragment(accesses: List<ResourceAccess> = emptyList(), stalePixel: Boolean = false): RuntimeFragment {
        val sources = mutableMapOf<String, RuntimeSource>()
        fun module(stage: String, entry: String, stale: Boolean = false): ShaderModule {
            val text = "void $entry() {}"
            val current = if (stale) "// edited\n$text" else text
            val file = LightVirtualFile("$entry.slang", current)
            sources[file.path] = RuntimeSource(file, ShaderSource(file.path, current))
            return shader.copy(
                stage = stage, entry = "main", sourceEntry = entry,
                sources = listOf(DebugSource(file.path, sourceDigest(text))),
            )
        }
        val frame = FrameAnalysis(
            shaders = mapOf("v" to module("Vertex", "transform"), "p" to module("Pixel", "shade", stalePixel)),
            resources = listOf(GpuResource("buffer", "Buffer")),
            events = listOf(FrameEvent(5, accesses = accesses, shaders = listOf("v", "p"))),
        )
        val capture = CaptureMetadata(
            CaptureHeader("D3D12", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
            null, null, 1, 0, setOf("Vertex", "Pixel"), true, frame,
        )
        val workspace = ShaderWorkspace(emptyMap(), "config", prepared = sources.values.map { it.source })
        return runtimeFragment("frame.rdc", 0, capture, ResourceVersions(capture, workspace, "config"), sources)
    }
}
