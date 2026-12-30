package slanglsp.renderdoc

import com.intellij.testFramework.LightVirtualFile
import slanglsp.analysis.sourceDigest
import slanglsp.gpu.connections.ResourceFixture
import slanglsp.gpu.runtime.CaptureHistory
import slanglsp.gpu.runtime.ConnectionIndex
import slanglsp.gpu.runtime.RuntimeSource
import slanglsp.gpu.runtime.ShaderSource
import slanglsp.gpu.runtime.runtimeFragment
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.bindingRows
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.CaptureQueries
import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.ShaderWorkspace
import slanglsp.gpu.validation.interfaces.stageCapture

@EnabledIfEnvironmentVariable(named = "SLANG_GPU_SCALE", matches = "1")
@Tag("gpu")
@Tag("benchmark")
internal class GpuScaleTest : ResourceFixture() {
    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
    private val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
    @Volatile
    private var sink: Any? = null

    private fun report(label: String, measurements: List<Long>) {
        val sorted = measurements.sorted()
        fun percentile(p: Int) = sorted[(sorted.lastIndex * p + 99) / 100]
        println("Scale $label n=${sorted.size} median=${percentile(50)} p95=${percentile(95)} p99=${percentile(99)} ns")
    }

    private inline fun measure(label: String, samples: Int = 101, work: () -> Any) {
        repeat(3) { sink = work() }
        pools.forEach { it.resetPeakUsage() }
        val bytes = threads.currentThreadAllocatedBytes
        val times = List(samples) { measureNanoTime { sink = work() } }
        val allocated = (threads.currentThreadAllocatedBytes - bytes) / samples
        val peak = pools.sumOf { it.peakUsage.used }
        report("$label allocatedBytes=$allocated peakPoolBytes=$peak", times)
        sink = null
    }

    @Test
    fun repeatedPipelineDraws() {
        val output = Signature(slot = 0, system = "Undefined", type = "Float", components = 2)
        val fixture = stageCapture(
            ShaderModule(stage = "Vertex", encoding = "SPIRV", outputs = listOf(output)),
            ShaderModule(stage = "Pixel", encoding = "SPIRV", inputs = listOf(output.copy(components = 3))),
        )
        val draw = fixture.analysis.events.last()
        for (count in listOf(10_000, 100_000)) {
            val events = List(count) { draw.copy(id = it + 1L) }
            val capture = fixture.copy(analysis = fixture.analysis.copy(events = events))
            val history = CaptureHistory(capture)
            val index = history.observations.stageInterfaces
            check(index.conflicts("f").single().event == 1L)
            measure("pipeline=$count observations", 11) { slanglsp.gpu.runtime.RecordedObservations(history) }
            measure("pipeline=$count cachedConflict", 1001) { index.conflicts("f").single() }
        }
    }

    @Test
    fun mappedEditorProjection() {
        val output = LightVirtualFile("draw.slang", producer)
        val input = LightVirtualFile("post.slang", consumer)
        val texts = mapOf(output.path to producer, input.path to consumer)
        val sources = listOf(output, input).associate { file ->
            file.path to RuntimeSource(file, ShaderSource(file.path, texts.getValue(file.path)))
        }
        val workspace = ShaderWorkspace(emptyMap(), "config", prepared = sources.values.map { it.source })
        val edit = "\n$consumer"
        val editedSources = sources + (input.path to RuntimeSource(input, ShaderSource(input.path, edit)))
        val changed = ShaderWorkspace(emptyMap(), "config", prepared = editedSources.values.map { it.source })
        val writer = ShaderModule(
            stage = "Pixel", entry = "draw", sources = listOf(DebugSource(output.path, sourceDigest(producer))),
            outputs = listOf(Signature(slot = 1, system = "ColorOutput")),
        )
        val reader = ShaderModule(
            stage = "Pixel", entry = "post", sources = listOf(DebugSource(input.path, sourceDigest(consumer))),
            bindings = listOf(Binding("read", "bloom", 2, 1)),
        )
        val region = Region(mips = 1, layers = 1)
        val write = ResourceAccess("image", AccessMode.WRITE, "ColorTarget", shader = "a", region = region, slot = 1)
        val read = ResourceAccess("image", AccessMode.READ, "PS_Resource", shader = "b", region = region, slot = 1, space = 2)
        for (count in listOf(10_000, 100_000)) {
            val events = List(count + 1) {
                if (it == 0) FrameEvent(1, accesses = listOf(write), shaders = listOf("a"))
                else FrameEvent(it + 1L, accesses = listOf(read), shaders = listOf("b"))
            }
            val frame = FrameAnalysis(
                shaders = mapOf("a" to writer, "b" to reader), events = events,
                resources = listOf(GpuResource("image", "Texture")),
            )
            val capture = CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame", null, null, null, null, false,
                null, null, count + 1L, 0, setOf("Pixel"), true, frame,
            )
            val history = CaptureHistory(capture)
            val versions = ResourceVersions(history, workspace, "config")
            val sample = runtimeFragment("frame", 0, versions, sources)
            check(sample.verifiedCount == count) { "Verified ${sample.verifiedCount} of $count" }
            val links = sample.files.getValue(output.path).links.values.single()
            check(links.size == count)
            check(links.representatives().single().runtime?.read == 2L)
            check(sample.files.getValue(input.path).choices.values.any { it.last().event == count + 1L })
            measure("mapped=$count cold", 11) {
                runtimeFragment("frame", 0, ResourceVersions(capture, workspace, "config"), sources)
            }
            measure("mapped=$count history", 11) { CaptureHistory(capture) }
            measure("mapped=$count confidence", 11) { ResourceVersions(history, workspace, "config") }
            measure("mapped=$count projection", 11) { runtimeFragment("frame", 0, versions, sources) }
            val edited = ResourceVersions(history, changed, "config", versions)
            check(edited.verifiedMatch("b") == null)
            measure("mapped=$count staleProjection", 11) { runtimeFragment("frame", 0, edited, editedSources) }
            measure("mapped=$count editAndUndo", 11) {
                val stale = ResourceVersions(history, changed, "config", versions)
                val hidden = runtimeFragment("frame", 0, stale, editedSources)
                check(hidden.files.getValue(output.path).links.isEmpty())
                val restored = ResourceVersions(history, workspace, "config", stale)
                runtimeFragment("frame", 0, restored, sources).also { check(it.verifiedCount == count) }
            }
            measure("mapped=$count navigation", 101) { links.representatives().single() }
        }
    }

    @Test
    fun bindingPopup() {
        for (count in listOf(128, 100_000)) {
            val columns = IntArray(count * 8)
            for (index in 0 until count) columns[index * 8 + 1] = index
            val slots = DescriptorTable(columns, listOf(""), DescriptorSummary(0, 1))
            val access = ResourceAccess("image", AccessMode.READ, slot = count - 1L, space = 0)
            val event = FrameEvent(1, accesses = listOf(access), descriptors = slots)
            val capture = CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame", null, null, null, null, false,
                null, null, 1, 0, emptySet(), false, FrameAnalysis(events = listOf(event)),
            )
            val versions = ResourceVersions(capture, ShaderWorkspace(emptyMap(), ""), "")
            val fragment = RuntimeFragment("frame", 1, versions, emptySet(), emptyMap(), emptyMap(), emptyMap())
            val choice = CaptureChoice(fragment, CapturedSite("frame", 1, 0))
            val rows = choice.bindingRows()
            check(rows.size == count && rows.selection == count - 1)
            measure("bindings=$count prepare") { choice.bindingRows() }
            measure("bindings=$count lastPage") { List(64) { rows[count - 64 + it] } }
        }
    }

    @Test
    fun remapRecordedHistory() {
        val region = Region(mips = 1, layers = 1)
        val write = ResourceAccess("image", AccessMode.WRITE, "ColorTarget", shader = "a", region = region, slot = 0)
        val read = ResourceAccess("image", AccessMode.READ, "PS_Resource", shader = "b", region = region, slot = 0)
        val events = List(100_000) { FrameEvent(it + 1L, accesses = listOf(if (it % 2 == 0) write else read)) }
        val frame = FrameAnalysis(events = events, resources = listOf(GpuResource("image", "Texture")))
        val capture = CaptureMetadata(
            CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame", null, null, null, null, false,
            null, null, events.size.toLong(), 0, emptySet(), false, frame,
        )
        val workspace = ShaderWorkspace(emptyMap(), "")
        val original = ResourceVersions(capture, workspace, "")
        check(original.connections.size == events.size / 2)
        measure("events=${events.size} rebuild", 51) { ResourceVersions(capture, workspace, "") }
        measure("events=${events.size} remap", 51) { ResourceVersions(original.history, workspace, "") }
    }

    @Test
    fun repeatedTextureWrites() {
        val image = GpuResource("image", "Texture", width = 256, height = 256, layers = 1, mips = 1)
        val workspace = ShaderWorkspace(emptyMap(), "")
        for (partial in listOf(false, true)) {
            val write = ResourceAccess(
                image.id, AccessMode.WRITE, "ColorTarget", region = Region(mips = 1, layers = 1), partial = partial,
            )
            for (size in listOf(500, 1_000, 2_000)) {
                val events = List(size) { FrameEvent(it + 1L, listOf("Drawcall"), listOf(write)) }
                val capture = CaptureMetadata(
                    CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame", null, null, null, null, false,
                    null, null, size.toLong(), 0, emptySet(), false, FrameAnalysis(resources = listOf(image), events = events),
                )
                measure("writes=$size partial=$partial", 21) {
                    ResourceVersions(capture, workspace, "").also { check(it.versions(image.id).size == size) }
                }
            }
        }
    }

    @Test
    fun scale() {
        val region = Region(mips = 1, layers = 1)
        val write = ResourceAccess("image", AccessMode.WRITE, "ColorTarget", shader = "a", region = region, slot = 0)
        val read = ResourceAccess("image", AccessMode.READ, "PS_Resource", shader = "b", region = region, slot = 0)
        val first = FrameEvent(1, accesses = listOf(write))
        val reads = listOf(read)
        val workspace = ShaderWorkspace(emptyMap(), "", mapOf("a.spv" to "a", "b.spv" to "b"))
        val shader = ShaderModule(binary = "a", stage = "Pixel", outputs = listOf(Signature(slot = 0, system = "ColorOutput")))
        val consumer = ShaderModule(binary = "b", stage = "Pixel", bindings = listOf(Binding(kind = "read", slot = 0)))
        for (size in listOf(10, 100, 1_000, 10_000, 100_000, 1_000_000)) {
            val events = List(size + 1) { if (it == 0) first else FrameEvent(it + 1L, accesses = reads) }
            val frame = FrameAnalysis(
                shaders = mapOf("a" to shader, "b" to consumer), events = events,
                resources = listOf(GpuResource("image", "Texture")),
            )
            val capture = CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame", null, null, null, null, false,
                null, null, size + 1L, 0, setOf("Pixel"), false, frame,
            )
            val samples = if (size >= 100_000) 21 else 101
            measure("pairs=$size", samples) {
                LongArray(size * 2) { if (it % 2 == 0) first.id else events[it / 2 + 1].id }
            }
            measure("connections=$size", samples) {
                ResourceVersions(capture, workspace, "").also { check(it.connections.size == size) }
            }
            if (size >= 100_000) {
                val versions = ResourceVersions(capture, workspace, "")
                measure("editorIndexes=$size", samples) {
                    ConnectionIndex(versions.history, byReader = true) to ConnectionIndex(versions.history, byReader = false)
                }
                measure("reusedIndexes=$size", samples) {
                    CaptureQueries(versions).also { check(it.consumers[first.id]?.size == size) }
                }
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    fun realFrame(@TempDir temp: Path) {
        val path = Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE"))
        val runtime = RenderDocRuntime()
        val timings = mutableMapOf<String, MutableList<Long>>()
        val samples = runBlocking { List(21) { runtime.inspect(path) } }
        for (capture in samples) {
            for ((stage, duration) in capture.analysis.timings) {
                timings.getOrPut(stage) { mutableListOf() }.add(duration)
            }
        }
        check(timings.keys.containsAll(listOf("open", "shaders", "resources")))
        timings.forEach { (key, values) -> report(key, values) }
        val revision = captureRevision(path)
        val fingerprint = revision.fingerprint()
        val imported = ImportedCapture(revision, samples.first())
        val file = temp.resolve("cache")
        val store = CaptureStore(file)
        measure("serialize") { store.save(imported, fingerprint) }
        measure("restore") { checkNotNull(CaptureStore(file).lookup(revision)) }
        val bytes = Files.readAllBytes(file)
        measure("rawWrite") { Files.write(temp.resolve("raw"), bytes) }
        measure("rawRead") { Files.readAllBytes(file) }
        measure("header", 21) { runBlocking { runtime.header(path) } }
    }
}
