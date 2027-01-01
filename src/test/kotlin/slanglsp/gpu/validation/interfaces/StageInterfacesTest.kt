package slanglsp.gpu.validation.interfaces

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.runtime.CaptureHistory
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature

internal fun stageCapture(vertex: ShaderModule, fragment: ShaderModule): CaptureMetadata {
    val draw = FrameEvent(19, flags = listOf("Drawcall"), shaders = listOf("f", "v"))
    val frame = FrameAnalysis(
        shaders = mapOf("v" to vertex, "f" to fragment),
        events = listOf(
            draw.copy(id = 1, flags = listOf("Dispatch")),
            draw.copy(id = 2, shaders = listOf("v", "geometry", "f")),
            draw, draw.copy(id = 23),
        ),
    )
    return CaptureMetadata(
        CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "digest", null, null, null, null, false,
        null, null, 3, 1, setOf("Vertex", "Pixel"), true, frame,
    )
}

@Tag("fast")
@Tag("gpu")
internal class StageInterfacesTest {
    private val field = Signature(slot = 3, system = "Undefined", components = 2, type = "Float")
    private val vertex = ShaderModule(stage = "Vertex", encoding = "SPIRV", outputs = listOf(field))
    private val fragment = ShaderModule(stage = "Pixel", encoding = "SPIRV", inputs = listOf(field.copy(type = "UInt")))

    @Test
    fun comparesLocationsOncePerDirectDrawPair() {
        val index = CaptureHistory(stageCapture(vertex, fragment)).observations.stageInterfaces
        val conflict = index.conflicts("f").single()
        assertEquals(19L, conflict.event)
        assertEquals("v", conflict.vertex)
        assertEquals(field, conflict.output)
        assertEquals(fragment.inputs.single(), conflict.input)
        assertEquals(listOf("f"), index.consumers("v"))

        fun compare(input: Signature) =
            CaptureHistory(stageCapture(vertex, fragment.copy(inputs = listOf(input)))).observations.stageInterfaces.conflicts("f")
        assertNull(compare(field.copy(slot = 4)).single().output)
        assertEquals(field, compare(field.copy(components = 3)).single().output)
        assertTrue(compare(field.copy(name = "renamed", semantic = "OTHER")).isEmpty())
        assertTrue(compare(field.copy(components = 1)).isEmpty())
    }

    @Test
    fun preservesHalfAndOtherKnownLocationsBesideWideOutputs() {
        val half = field.copy(type = "Half")
        val wide = field.copy(slot = 0, components = 3, type = "Double")
        val outputs = listOf(wide, half).locations()
        assertNull(listOf(half, field.copy(slot = 1)).locations().firstConflict(outputs))
        assertEquals(field, listOf(wide, field).locations().firstConflict(outputs))
        assertNull(listOf(field).locations().firstConflict(listOf(half, half).locations()))
    }

    @Test
    fun ignoresUncertainOrUnsupportedInterfaces() {
        fun quiet(capture: CaptureMetadata) = assertTrue(CaptureHistory(capture).observations.stageInterfaces.conflicts("f").isEmpty())
        val capture = stageCapture(vertex, fragment)
        quiet(capture.copy(degraded = true))
        quiet(capture.copy(header = capture.header.copy(api = "D3D12")))
        quiet(stageCapture(vertex.copy(encoding = "DXIL"), fragment))
        quiet(stageCapture(vertex.copy(outputs = emptyList()), fragment))
        quiet(stageCapture(vertex.copy(outputs = listOf(field, field, field)), fragment))
        quiet(stageCapture(vertex, fragment.copy(inputs = fragment.inputs + field)))
        for (unsupported in listOf(
            field.copy(type = "Double"), field.copy(system = "Position"), field.copy(system = ""),
            field.copy(slot = -1), field.copy(components = 0), field.copy(type = ""),
        )) {
            quiet(stageCapture(vertex.copy(outputs = listOf(unsupported)), fragment))
        }
    }
}
