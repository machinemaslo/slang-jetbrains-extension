package slanglsp.gpu.runtime

import com.google.gson.Gson
import slanglsp.analysis.sourceDigest
import com.intellij.testFramework.LightVirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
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
import slanglsp.renderdoc.Signature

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
    fun wideReflectionIndexPreservesAmbiguityAndIsNeverSerialized() {
        val bindings = shader.bindings + List(300) { input.copy(slot = it + 3L) }
        val outputs = List(8) { Signature(system = "ColorOutput", slot = it.toLong()) }
        val wide = shader.copy(bindings = bindings, outputs = outputs)
        val gson = Gson()
        val original = gson.toJson(wide)
        assertEquals(input, wide.binding(read.copy(element = 1)))
        assertEquals(null, wide.binding(read.copy(element = 2)))
        assertEquals(storage, wide.binding(read.copy(evidence = "PS_RWResource")))
        assertEquals(outputs[2], wide.colorOutput(read))
        assertEquals(original, gson.toJson(wide))
        val decoded = gson.fromJson(original, ShaderModule::class.java)
        assertEquals(bindings.last(), decoded.binding(read.copy(slot = 302)))
        val duplicate = decoded.copy(bindings = bindings + listOf(input, input), outputs = outputs + listOf(outputs[2], outputs[2]))
        assertEquals(null, duplicate.binding(read))
        assertEquals(null, duplicate.colorOutput(read))
        assertFalse(duplicate.supports(read))
        assertEquals(uniform, duplicate.binding(read.copy(evidence = "PS_Constants")))
    }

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
        assertEquals(module.declaredAddress(input), current.source.declarations.unique("input")?.address)
        for (invalid in listOf(
            text.replace("2, 1", "3, 1"),
            "$text\n[[vk::binding(2, 1)]] Texture2D<float4> other;",
            "$text\n[[vk::binding(3, 1)]] Texture2D<float4> input;",
        )) {
            val candidate = endpoint(invalid)
            assertFalse(module.declaredAddress(input) == candidate.source.declarations.unique("input")?.address)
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
    fun onlyCurrentShadersHaveVerifiedEntries() {
        val current = fragment()

        assertTrue("p" in current.entries)
        val changed = fragment(stalePixel = true)
        assertEquals(null, changed.versions.verifiedMatch("p"))
        assertTrue("v" in changed.entries)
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
        return runtimeFragment("frame.rdc", 0, ResourceVersions(capture, workspace, "config"), sources)
    }
}
