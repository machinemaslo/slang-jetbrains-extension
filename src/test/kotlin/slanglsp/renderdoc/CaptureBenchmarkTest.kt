package slanglsp.renderdoc

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.SourceInventory
import slanglsp.analysis.sourceDigest

@Tag("benchmark")
@EnabledIfEnvironmentVariable(named = "SLANG_GPU_BENCH", matches = "1")
@Tag("gpu")
internal class CaptureBenchmarkTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_GPU_WORKSPACE", matches = "1000|10000|50000|100000")
    fun indexedWorkspace(@TempDir temp: Path) {
        val count = System.getenv("SLANG_GPU_WORKSPACE").toInt()
        val root = temp.toRealPath()
        for (i in 0 until count) {
            val directory = root.resolve("group${i / 500}")
            if (i % 500 == 0) Files.createDirectory(directory)
            Files.writeString(directory.resolve("shader$i.slang"), "float value$i;\n")
        }
        val source = "float main() { return 1; }\n"
        val file = Files.writeString(root.resolve("active.slang"), source)
        val shader = ShaderModule(stage = "Pixel", entry = "main", sources = listOf(DebugSource("active.slang", sourceDigest(source))))
        val metadata = CaptureMetadata(CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame",
            null, null, null, null, false, null, null, 1, 0, emptySet(), true, FrameAnalysis(shaders = mapOf("a" to shader)))
        val fixture = NativeServerSupport.isolatedFixture("ShaderInventory")
        runInEdtAndWait { fixture.setUp() }
        try {
            val folder = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root))
            folder.refresh(false, true)
            runInEdtAndWait { ModuleRootModificationUtil.addContentRoot(fixture.module, root.toString()) }
            val inventory = SourceInventory(fixture.project)
            runBlocking(Dispatchers.IO) {
                suspend fun select() = checkNotNull(inventory.select(mapOf("frame" to metadata)))
                val first = measureNanoTime { assertEquals(file.toString().replace('\\', '/'), select().sources.keys.single()) }
                val samples = List(101) { measureNanoTime { check(select().sources.size == 1) } }.sorted()
                assertEquals(1, inventory.extractions)
                println("Indexed files=$count firstNs=$first warmMedianNs=${samples[50]} warmP99Ns=${samples[99]} extractions=1")
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
    fun runtimeLookup(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val links = project.service<ResourceLinks>()
        val static = links.indexForTests
        checkNotNull(NativeServerSupport.awaitResult { static.scans.takeIf { it > 0 } })
        runReadActionBlocking {
            val input = checkNotNull(target.findElementAt(target.text.indexOf("gDirectTexture")))
            val offset = input.textOffset
            val key = target.virtualFile.path
            fun measure(label: String, expected: Int = 1, query: () -> Int) {
                var hits = 0
                val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                val bytes = threads.currentThreadAllocatedBytes
                val times = LongArray(101) {
                    measureNanoTime { repeat(1000) { hits += query() } } / 1000
                }.sorted()
                val allocated = (threads.currentThreadAllocatedBytes - bytes) / 101000
                assertEquals(101000 * expected, hits)
                println("GPU runtime $label median=${times[50]} p95=${times[95]} p99=${times[99]} ns bytes=$allocated")
            }
            val snapshot = index.snapshot
            measure("reference") { snapshot.files.getValue(key).links.size }
            measure("lookup") { index.snapshot.files[key]?.links?.get(offset)?.size ?: 0 }
            measure("IDE") { links.targets(target)[offset]?.size ?: 0 }
            measure("reverse") { snapshot.dependencies.getValue(key).size }
            measure("invalidate", 2) {
                snapshot.dependencies.getValue(key).flatMapTo(hashSetOf()) { snapshot.fragments.getValue(it).files.keys }.size
            }
        }
    }
}
