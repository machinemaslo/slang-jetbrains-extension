package slanglsp.gpu.connections

import slanglsp.gpu.connections.query.ResourceLinks
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import slanglsp.analysis.sourceDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.editor.NativeServerSupport

@Tag("benchmark")
@Tag("gpu")
internal class ResourceBenchmarkTest : ResourceFixture() {
    @Test
    fun warmLookup() {
        val fixture = NativeServerSupport.isolatedFixture("ResourceLinks")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("shade.slang", producer)
                fixture.addFileToProject("post.slang", consumer)
                fixture.addFileToProject("frame.slang-gpu.tsv", trace())
            }
            checkNotNull(NativeServerSupport.awaitResult {
                runReadActionBlocking { fixture.project.service<ResourceLinks>().targets(source).takeIf { it.isNotEmpty() } }
            })
            runReadActionBlocking {
                val service = fixture.project.service<ResourceLinks>()
                var hits = 0
                val times = LongArray(101) {
                    measureNanoTime {
                        repeat(100) { hits += service.targets(source).size }
                    } / 100
                }.sorted()
                assertEquals(10100, hits)
                println("GPU IDE warm lookup median=${times[50]} p95=${times[95]} ns")
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_GPU_SOURCE", matches = ".+")
    fun reportWorkspaceLinks() {
        val root = Path.of(System.getenv("SLANG_GPU_SOURCE"))
        val files = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.toString().substringAfterLast('.') in setOf("slang", "ccm", "cpp", "hpp") }
                .toList().associate { root.relativize(it).toString() to Files.readString(it) }
        }
        fun build() = ResourceGraph(files.mapValues { (path, text) ->
            if (path.endsWith(".slang")) shaderFacts(text) else hostFacts(text)
        })
        val graph = build()
        val times = LongArray(31) { measureNanoTime { build() } }.sorted()
        println("GPU ${files.size} files parse+join median=${times[15]} p95=${times[29]} ns")
        for (path in files.keys) {
            for (link in graph.targets(path).values.flatten()) {
                println("GPU $path:${link.source.name} -> ${link.view} -> ${link.target.path}:${link.target.fact.name}")
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_GPU_BENCH", matches = "1")
    fun benchmark() {
        val p = shaderFacts(producer)
        val c = shaderFacts(consumer)
        val offset = producer.indexOf("glow")
        for (count in listOf(10, 100, 1000, 10000)) {
            val files = buildMap {
                repeat(count) {
                    put("$it/producer.slang", p)
                    put("$it/consumer.slang", c)
                    put("$it/trace", traceFacts(trace("producer.slang", "consumer.slang")))
                }
            }
            val keys = Array(count) { "$it/producer.slang" }
            var graph = ResourceGraph(files)
            fun time(reps: Int, block: () -> Unit): String {
                repeat(5) { repeat(reps) { block() } }
                val times = LongArray(41) { measureNanoTime { repeat(reps) { block() } } / reps }.sorted()
                return "median=${times[20]} p95=${times[38]} ns"
            }
            var hits = 0
            val build = time(1) { graph = ResourceGraph(files) }
            val changed = "\n$producer"
            val updatedTrace = trace("producer.slang", "consumer.slang").replace(sourceDigest(producer), sourceDigest(changed))
            val edit = mapOf(keys.first() to shaderFacts(changed), "0/trace" to traceFacts(updatedTrace))
            val incremental = time(1) {
                val updated = ResourceGraph(edit, previous = graph)
                check(updated.joins == 1)
                check(updated.targets(keys.first())[offset + 1]?.size == 1)
                check(updated.targets(keys.last()) === graph.targets(keys.last()))
            }
            var next = 0
            val baseline = keys.associateWith { checkNotNull(graph.targets(it)[offset]) }
            val singleMap = time(10000) {
                hits += baseline.getValue(keys[next++ % count]).size
            }
            assertEquals(460000, hits)
            hits = 0
            val warm = time(10000) {
                val path = keys[next++ % count]
                hits += graph.targets(path)[offset]?.size ?: 0
            }
            assertEquals(460000, hits)
            println("GPU edges=$count graph=$build incremental=$incremental lookup=$warm single-map=$singleMap")
        }
    }
}
