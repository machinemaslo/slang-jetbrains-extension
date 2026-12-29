package slanglsp.gpu.runtime

import com.intellij.testFramework.LightVirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.connections.ResourceFixture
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
import slanglsp.renderdoc.Signature

@Tag("gpu")
@Tag("platform")
internal class RuntimeProjectionTest : ResourceFixture() {
    @Test
    fun editingOnePipelineMatchesColdProjectionAndSkipsIndependentRuns() {
        val pipelines = listOf("left", "middle", "right")
        val sources = linkedMapOf<String, RuntimeSource>()
        val shaders = linkedMapOf<String, ShaderModule>()
        val events = arrayListOf<FrameEvent>()
        val region = Region(mips = 1, layers = 1)
        fun module(id: String, text: String, shader: ShaderModule) {
            val file = LightVirtualFile("$id.slang", text)
            val source = ShaderSource(file.path, text)
            sources[file.path] = RuntimeSource(file, source)
            shaders[id] = shader.copy(sources = listOf(DebugSource(file.path, source.digest)))
        }
        fun draw(access: ResourceAccess) {
            events.add(FrameEvent(events.size + 1L, accesses = listOf(access), shaders = listOf(access.shader)))
        }
        for (id in pipelines) {
            module("$id-write", "$producer\n// $id", ShaderModule(
                stage = "Pixel", entry = "draw", outputs = listOf(Signature(slot = 1, system = "ColorOutput")),
            ))
            draw(ResourceAccess(id, AccessMode.WRITE, "ColorTarget", shader = "$id-write", region = region, slot = 1))
            for (part in 0..1) {
                module("$id-read$part", "$consumer\n// $id $part", ShaderModule(
                    stage = "Pixel", entry = "post", bindings = listOf(Binding("read", "bloom", 2, 1)),
                ))
            }
            repeat(600) {
                val part = if (id == "right") 0 else it % 2
                draw(ResourceAccess(id, AccessMode.READ, "PS_Resource", shader = "$id-read$part",
                    region = region, slot = 1, space = 2))
            }
        }
        val frame = FrameAnalysis(shaders = shaders, events = events, resources = pipelines.map { GpuResource(it, "Texture") })
        val history = CaptureHistory(CaptureMetadata(
            CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
            null, null, events.size.toLong(), 0, setOf("Pixel"), true, frame,
        ))
        val visited = arrayListOf<Int>()
        history.observations.forEachRun(setOf("middle-read0")) { start, count ->
            assertEquals(1, count)
            visited.add(start)
        }
        assertEquals((600 until 1200 step 2).toList(), visited)
        val spanning = arrayListOf<Pair<Int, Int>>()
        history.observations.forEachRun(emptySet()) { start, count -> spanning.add(start to count) }
        history.observations.forEachRun(setOf("right-write", "right-read0")) { start, count ->
            spanning.add(start to count)
        }
        assertEquals(listOf(1200 to 600), spanning)
        fun project(files: Map<String, RuntimeSource>, previous: RuntimeFragment? = null): RuntimeFragment {
            val workspace = ShaderWorkspace(emptyMap(), "config", prepared = files.values.map { it.source })
            val versions = ResourceVersions(history, workspace, "config", previous?.versions)
            return runtimeFragment("frame", 0, versions, files, previous = previous)
        }
        val initial = project(sources)
        assertEquals(1800, initial.verifiedCount)
        val reader = shaders.getValue("middle-read0").sources.single().path
        val writer = shaders.getValue("middle-write").sources.single().path
        val file = sources.getValue(reader).file
        val edited = sources + (reader to RuntimeSource(file, ShaderSource(reader, "// stale")))
        var previous = initial
        for (files in listOf(edited, sources)) {
            val incremental = project(files, previous)
            val cold = project(files)
            assertEquals(cold.verifiedCount, incremental.verifiedCount)
            assertEquals(cold.entries, incremental.entries)
            assertEquals(cold.reviewSources, incremental.reviewSources)
            assertEquals(cold.previewFiles, incremental.previewFiles)
            assertEquals(cold.declarations, incremental.declarations)
            assertEquals(cold.outputsByBinding, incremental.outputsByBinding)
            assertEquals(cold.files.keys, incremental.files.keys)
            for ((path, expected) in cold.files) {
                val actual = incremental.files.getValue(path)
                if (path != reader && path != writer) assertSame(initial.files[path], actual)
                assertEquals(expected.links, actual.links)
                assertEquals(expected.eventCounts, actual.eventCounts)
                assertEquals(expected.destinationCounts, actual.destinationCounts)
                assertEquals(expected.choices, actual.choices)
            }
            previous = incremental
        }
    }
}
