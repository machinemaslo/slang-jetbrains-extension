package slanglsp.gpu.runtime

import slanglsp.analysis.sourceDigest
import com.intellij.testFramework.LightVirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

@Tag("gpu")
@Tag("platform")
internal class RuntimeBufferTest {
    private val source = """
        struct Tile { float scale; float4 tint; float weight; };
        [[vk::binding(1, 0)]] StructuredBuffer<Tile> records;
        [shader("compute")] void dispatch() { let x = records[0].tint; }
    """.trimIndent()

    private val binding = Binding(
        "read", "records", 0, 1, record = "Tile", stride = 48,
        offsets = mapOf("scale" to 0L, "tint" to 16L, "weight" to 32L),
    )
    private val read = ResourceAccess(
        "buffer", AccessMode.READ, "CS_Resource", shader = "shader", slot = 1, space = 0,
        region = Region(offset = 96, size = 480), stride = 48,
    )

    private fun fragment(access: ResourceAccess, current: Boolean = true, copies: Int = 1): RuntimeFragment {
        val file = LightVirtualFile("tiles.slang", source)
        val shader = ShaderModule(
            stage = "Compute", entry = "dispatch", sources = listOf(DebugSource(file.path, sourceDigest(source))),
            bindings = listOf(binding),
        )
        val frame = FrameAnalysis(
            shaders = mapOf("shader" to shader), resources = listOf(GpuResource("buffer", "Buffer", size = 960)),
            events = listOf(FrameEvent(5, accesses = List(copies) { access }, shaders = listOf("shader"))),
        )
        val capture = CaptureMetadata(
            CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
            null, null, 0, 1, setOf("Compute"), true, frame,
        )
        val workspace = ShaderWorkspace(mapOf(file.path to source), if (current) "config" else "new")
        val versions = ResourceVersions(capture, workspace, "config")
        return runtimeFragment(
            "frame.rdc", 0, capture, versions, mapOf(file.path to RuntimeSource(file, ShaderSource(file.path, source))),
        )
    }

    @Test
    fun identicalAccessesKeepEventLocalOrdinalsForLayoutsAndFindings() {
        val observations = fragment(read, copies = 2).files.values.single().buffers.getValue(source.indexOf("Tile"))
        assertEquals(setOf(0, 1), observations.map { it.reference.access.ordinal }.toSet())
        assertTrue(observations.all { it.reference.access.offset == 96L && it.reference.access.size == 480L })
        val invalid = fragment(read.copy(stride = 64), copies = 2).files.values.single()
        assertEquals(setOf(0, 1), invalid.findings.values.single().map { it.reference.access.ordinal }.toSet())
    }

    @Test
    fun derivesCountsFromAccessedRangeAndProtectsObservedFields() {
        val fragment = fragment(read)
        assertEquals(5L, fragment.events.getValue("buffer").single().id)
        val file = fragment.files.values.single()
        val record = file.buffers.getValue(source.indexOf("Tile")).single()
        assertEquals(10L, record.count)
        assertEquals(96L, record.offset)
        assertEquals(32L, record.offsets["weight"])
        assertTrue(source.indexOf("records") in file.used)
        assertTrue(source.indexOf("tint") in file.used)
        assertFalse(source.indexOf("float4") in file.used)
        assertEquals(null, record.copy(bytes = 481).count)
    }

    @Test
    fun withholdsLayoutForStaleBoundOnlyOrConflictingEvidence() {
        assertTrue(fragment(read, current = false).files.isEmpty())
        val bound = fragment(read.copy(evidence = "bound")).files.values.single()
        assertTrue(bound.buffers.isEmpty())
        assertFalse(source.indexOf("records") in bound.used)
        assertTrue(fragment(read.copy(stride = 64)).files.values.single().buffers.isEmpty())
    }
}
