package slanglsp.renderdoc

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import java.nio.file.Path
import kotlin.system.measureNanoTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.runtime.RuntimeIndex

@Tag("benchmark")
@EnabledIfEnvironmentVariable(named = "SLANG_GPU_BENCH", matches = "1")
@Tag("gpu")
internal class CaptureBenchmarkTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
    fun runtimeLookup(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        runReadActionBlocking {
            val input = checkNotNull(target.findElementAt(target.text.indexOf("gDirectTexture")))
            val links = project.service<ResourceLinks>()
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
            measure("invalidate", 2) { snapshot.affected(snapshot.dependencies.getValue(key)).size }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_GRAPH_PROFILE", matches = "1")
    fun realGraph(@TempDir temp: Path) = withExtendedCapture {
        profileGraph(project, path, graph.capture, scene, temp)
    }
}
