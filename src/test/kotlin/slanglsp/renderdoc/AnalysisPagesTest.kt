package slanglsp.renderdoc

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.gpu.runtime.previewToolchain

@Tag("gpu")
@Tag("platform")
internal class AnalysisPagesTest {
    @Test
    fun layoutReferencesMustPointBackToRecordedDescriptors(@TempDir directory: Path) {
        fun decode(reference: Int): List<FrameEvent> {
            val page = Files.writeString(directory.resolve("analysis-0.json"), """
                [{"id":1,"accesses":[],"descriptors":[{"space":0,"slot":1}]},
                 {"id":2,"accesses":[],"descriptorRef":$reference,"constantCoverage":"limited"}]
            """.trimIndent())
            val revision = captureRevision(page)
            val reply = """
                {"protocol":1,"data":{"sha256":"${"b".repeat(64)}","api":"Vulkan","machine":"local",
                "support":"Supported","degraded":false,"frame":1,"time":0,"draws":2,"dispatches":0,
                "stages":[],"debug":false,"analysis":{"version":$ANALYSIS_VERSION,"renderDoc":"test",
                "pages":[{"section":"events","size":${revision.size},"digest":"${revision.sha256()}"}]}}}
            """.encodeToByteArray()
            return RenderDocOperation.Inspect.reply(reply, directory).analysis.events
        }
        val events = decode(0)
        assertSame(events.first().descriptors, events.last().descriptors)
        assertTrue(events.last().incomplete)
        assertThrows(RenderDocException::class.java) { decode(1) }
        assertThrows(RenderDocException::class.java) { decode(-1) }
    }

    @Test
    fun compilerAndLibraryReplacementInvalidateThePreviewKey(@TempDir directory: Path) {
        val executable = Files.writeString(directory.resolve("compiler"), "first")
        val library = directory.resolve(System.mapLibraryName("slang-compiler"))
        val initial = previewToolchain(executable)
        Files.writeString(library, "library")
        val linked = previewToolchain(executable)
        assertNotEquals(initial, linked)
        Files.writeString(executable, "replacement")
        assertNotEquals(linked, previewToolchain(executable))
    }

    @Test
    fun twoMaximumSizeShadersStayOutsideTheRequestEnvelope(@TempDir directory: Path) {
        val bytes = ByteArray(4_194_304)
        val second = ShaderReplacement(2, "Pixel", "b", Base64.getEncoder().encodeToString(bytes))
        val first = second.copy(event = 1, stage = "Compute", additional = listOf(second))
        val operation = RenderDocOperation.Images(listOf(ImageRequest("target", 2, false, 0, 0)), first)
        val request = operation.request(ReplayHost(directory, false), null, directory = directory)
        assertTrue(request.length < 1024)
        for (index in 0..1) assertEquals(bytes.size.toLong(), Files.size(directory.resolve("shader-$index.spv")))
    }

    @Test
    fun validatesLargeFramesOnePageAtATime(@TempDir directory: Path) {
        val padding = "x".repeat(600)
        var total = 0L
        val pages = List(15) { page ->
            val text = (1..1000).joinToString(",", "[", "]") {
                """{"id":${1000 * page + it},"flags":["$padding"],"accesses":[]}"""
            }
            val file = Files.writeString(directory.resolve("analysis-$page.json"), text)
            val revision = captureRevision(file)
            total += revision.size
            """{"section":"events","size":${revision.size},"digest":"${revision.sha256()}"}"""
        }
        assertTrue(total > MAX_REPLY_BYTES)
        val reply = """
            {"protocol":1,"data":{"sha256":"${"a".repeat(64)}","api":"Vulkan","machine":"local",
            "support":"Supported","degraded":false,"frame":1,"time":0,"draws":15000,"dispatches":0,
            "stages":[],"debug":false,"analysis":{"version":$ANALYSIS_VERSION,"renderDoc":"test",
            "pages":[${pages.joinToString(",")}]}}}
        """.encodeToByteArray()
        val frame = RenderDocOperation.Inspect.reply(reply, directory).analysis
        assertEquals(15_000, frame.events.size)
        assertEquals(15_000L, frame.events.last().id)
        Files.writeString(directory.resolve("analysis-0.json"), "[]")
        assertThrows(RenderDocException::class.java) { RenderDocOperation.Inspect.reply(reply, directory) }
    }
}
