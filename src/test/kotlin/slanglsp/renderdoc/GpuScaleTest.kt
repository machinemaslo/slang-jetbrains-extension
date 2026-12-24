package slanglsp.renderdoc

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
import slanglsp.editor.rendergraph.Inspections
import slanglsp.editor.rendergraph.Mapping
import slanglsp.editor.rendergraph.renderTile
import slanglsp.editor.rendergraph.textureStatistics
import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.runtime.ShaderWorkspace
import slanglsp.gpu.graph.frameGraph

@EnabledIfEnvironmentVariable(named = "SLANG_GPU_SCALE", matches = "1")
@Tag("gpu")
@Tag("benchmark")
internal class GpuScaleTest {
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
    fun textureStatistics() = runBlocking {
        val spec = TileSpec(512, 512, 4, 1, "UNorm")
        val bytes = ByteArray(spec.width * spec.height * spec.channels) { it.toByte() }
        val tile = Texels(spec, bytes)
        val prior = Texels(spec, bytes.copyOf().apply { this[0] = 1 })
        measure("texture=render", 21) {
            renderTile(tile, prior, Mapping(), histogram = false).statistics.also { check(it.changed == 1) }
        }
        measure("texture=statistics", 21) {
            textureStatistics(tile, prior).also { check(it.changed == 1) }
        }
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
                val versions = ResourceVersions(capture, workspace, "")
                val graph = frameGraph(versions)
                measure("writes=$size partial=$partial", 21) {
                    Inspections(graph, versions).also { check(it.cards.size == size) }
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
