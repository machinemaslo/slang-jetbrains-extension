package slanglsp.renderdoc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
@Tag("gpu")
internal class AnalysisSamplesTest {
    private fun decode(name: String): FrameAnalysis {
        val sample = checkNotNull(javaClass.getResource("/renderdoc/v$ANALYSIS_VERSION/$name.json")).readText()
        val reply = """{"protocol":1,"data":{
            "api":"Vulkan","machine":"local","support":"Supported","sha256":"${"0".repeat(64)}",
            "degraded":false,"frame":0,"time":0,"draws":1,"dispatches":1,"stages":[],"debug":false,
            "analysis":$sample}}"""
        return RenderDocOperation.Inspect.reply(reply.toByteArray()).analysis
    }

    @Test
    fun preservesPartialWritesCopiesAndDistinctViews() {
        val frame = decode("observations")
        assertTrue(frame.events.first().accesses.single().partial)
        assertEquals(listOf(AccessMode.SOURCE, AccessMode.DESTINATION), frame.events[1].accesses.map { it.mode })
        val accesses = frame.events.last().accesses
        assertEquals(setOf("v1", "v2"), accesses.filter { it.resource == "b" }.map { it.view }.toSet())
        val shader = frame.shaders.values.single()
        assertTrue(shader.sources.isEmpty())
        assertEquals(10L, accesses.last().region.size / shader.bindings.single().stride)
    }

    @Test
    fun rejectsStaleAndMalformedSamples() {
        for (name in listOf("stale", "malformed")) {
            assertEquals(Failure.PROTOCOL, assertThrows(RenderDocException::class.java) { decode(name) }.reason)
        }
    }
}
