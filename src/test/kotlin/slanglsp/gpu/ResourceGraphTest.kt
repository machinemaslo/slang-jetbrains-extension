package slanglsp.gpu

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.SymbolDeclarationHandler
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedTargets

internal class ResourceGraphTest {
    private val producer = """
        struct Colors { float4 color : SV_Target0; float4 glow : SV_Target1; };
        [shader("fragment")] func draw() -> Colors { return Colors(float4(1), float4(2)); }
    """.trimIndent()

    private val consumer = """
        [[vk::binding(1, 2)]] Texture2D<float4> bloom;
        [shader("fragment")] float4 post() : SV_Target { return bloom.Load(int3(0)); }
    """.trimIndent()

    private fun trace(p: String = "shade.slang", c: String = "post.slang") =
        "slang-gpu-v1\nstore\timage3\t$p\tdraw\t${sourceDigest(producer)}\t-1\t1\n" +
            "sample\timage3\t$c\tpost\t${sourceDigest(consumer)}\t2\t1\n"

    @Test
    fun requiresExactTraceIdentityAndAnActualRead() {
        fun graph(rows: String, input: String = consumer) = ResourceGraph(
            mapOf("shade.slang" to shaderFacts(producer), "post.slang" to shaderFacts(input), "capture" to traceFacts(rows)),
        )
        val valid = graph(trace())
        val output = valid.targets("shade.slang").getValue(producer.indexOf("glow")).single()
        assertTrue(output.verified)
        assertEquals("bloom", output.target.fact.name)
        assertEquals("glow", valid.targets("post.slang").values.single().single().target.fact.name)
        assertTrue(graph(trace(), "$consumer ").targets("shade.slang").isEmpty())
        for (invalid in listOf(
            trace().replace("sample\timage3", "sample\timage4"), trace().replace("draw", "other"),
            trace().replace("\t2\t1", "\t3\t1"), trace().replace("shade.slang", "other/shade.slang"),
            trace() + "malformed", trace() + trace().lines()[1],
            trace().lines().let { "${it[0]}\n${it[2]}\n${it[1]}" },
        )) assertTrue(graph(invalid).targets("shade.slang").isEmpty())
        assertTrue(shaderFacts(consumer.replace("bloom.Load(int3(0))", "float4(1) /* bloom.Load(x) */")).isEmpty())
        assertTrue(shaderFacts(consumer.replace("post()", "post(Texture2D<float4> bloom)")).isEmpty())
        assertTrue(shaderFacts("#if USE_TEXTURE\n$consumer\n#endif").isEmpty())
        assertTrue(shaderFacts(producer.replace("float4 glow", "[[vk::location(4)]] float4 glow")).isEmpty())
    }

    @Test
    fun followsAttachmentRemappingAndDescriptorArraySlotsWithoutClaimingProof() {
        val host = """
            auto refs = Array { vk::AttachmentReference { .attachment = 1 }, vk::AttachmentReference { .attachment = 0 } };
            vk::SubpassDescription { .pColorAttachments = refs.data() };
            auto targets = Array { *radiance, *other };
            vk::FramebufferCreateInfo { .pAttachments = targets.data() };
            auto images = Array { *a, *b, *frames[n].radiance };
            for (auto k = 0u; k < images.size(); ++k) {
                infos[k] = vk::DescriptorImageInfo { .imageView = images[k], .imageLayout = layout };
                writes[k] = vk::WriteDescriptorSet {
                    .dstSet = k < 1u ? *sets.a[n] : *sets.b[n], .dstBinding = k < 1u ? k : k - 1u,
                    .descriptorType = vk::DescriptorType::eSampledImage, .pImageInfo = &infos[k]
                };
            }
            device.updateDescriptorSets(writes, {});
        """.trimIndent()
        val pipeline = """
            pipeline = screen::create(device, pass, layout, shaders::Post);
            auto descriptors = Array { *sets.z[n], *sets.a[n], *sets.b[n] };
            cmd.bindDescriptorSets(point, layout, 0, descriptors, {});
        """.trimIndent()
        fun graph(code: String): Map<Int, Set<Link>> {
            val facts = hostFacts(code) + hostFacts(pipeline) + hostFacts("screen::create(d,p,l,shaders::Shade,2);")
            return ResourceGraph(
                mapOf("shade.slang" to shaderFacts(producer), "post.slang" to shaderFacts(consumer), "host" to facts),
            ).targets("shade.slang")
        }
        val link = graph(host).getValue(producer.indexOf("glow")).single()
        assertFalse(link.verified)
        assertEquals("radiance", link.view)
        assertEquals("bloom", link.target.fact.name)
        assertTrue(graph(host.replace("frames[n].radiance", "frames[n].unknown")).isEmpty())
        assertTrue(graph(host.replace("k - 1u", "k - 2u")).isEmpty())
        assertTrue(graph("/* $host */").isEmpty())
        val direct = host.substringBefore("auto images") + """
            auto image = vk::DescriptorImageInfo { .imageView = radiance };
            device.updateDescriptorSets(vk::WriteDescriptorSet {
                .dstSet = sets.b, .dstBinding = 1, .descriptorType = vk::DescriptorType::eSampledImage,
                .pImageInfo = &image
            }, {});
        """
        assertEquals(link, graph(direct).values.single().single())
        assertTrue(graph("$direct\n$host".replaceFirst("= radiance", "= conflicting")).isEmpty())
    }

    @Test
    fun indexedLinksExpireOnUnsavedEdits() {
        val fixture = NativeServerSupport.isolatedFixture("ResourceLinks")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            lateinit var target: PsiFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("shade.slang", producer)
                target = fixture.addFileToProject("post.slang", consumer)
                fixture.addFileToProject("frame.slang-gpu.tsv", trace())
            }
            fun links() = runReadActionBlocking {
                verifiedTargets(target.findElementAt(consumer.indexOf("bloom"))!!, producer = true).map { it.text }
            }
            assertEquals(listOf("glow"), links())
            runReadActionBlocking {
                val output = source.findElementAt(producer.indexOf("glow"))!!
                val input = target.findElementAt(consumer.indexOf("bloom"))!!
                val markers = mutableListOf<LineMarkerInfo<*>>()
                ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
                assertTrue(markers.single().lineMarkerTooltip!!.contains("image3"))
                val definition = SymbolDeclarationHandler().getGotoDeclarationTargets(input, input.textOffset, null)
                assertEquals(output, definition?.singleOrNull())
                assertEquals("bloom", verifiedTargets(output, producer = false).single().text)
                assertTrue(resourceDocumentation(source, output.textOffset).contains("image3"))
                if (System.getenv("SLANG_GPU_BENCH") == "1") {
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
            }
            runInEdtAndWait {
                val manager = PsiDocumentManager.getInstance(fixture.project)
                val document = manager.getDocument(source)!!
                WriteCommandAction.runWriteCommandAction(fixture.project) { document.insertString(0, " ") }
                manager.commitDocument(document)
            }
            assertTrue(links().isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
    fun navigateCapturedPlayground() {
        val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
        val fixture = NativeServerSupport.isolatedFixture("RenderDocPlayground")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var resolve: PsiFile
            lateinit var tonemap: PsiFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fun load(name: String) = fixture.addFileToProject("renderdoc/$name", Files.readString(directory.resolve(name)))
                resolve = load("resolve.frag.slang")
                tonemap = load("tonemap.frag.slang")
                load("frame.slang-gpu.tsv")
            }
            runReadActionBlocking {
                val input = tonemap.findElementAt(tonemap.text.indexOf("gDirectTexture"))!!
                val output = resolve.findElementAt(resolve.text.indexOf("directEmission"))!!
                val handler = SymbolDeclarationHandler()
                assertEquals(output, handler.getGotoDeclarationTargets(input, input.textOffset, null)?.singleOrNull())
                assertEquals(listOf(input), verifiedTargets(output, producer = false))
                assertTrue(resourceDocumentation(resolve, output.textOffset).contains("ResourceId::"))
                val sky = resolve.findElementAt(resolve.text.indexOf("sky"))!!
                assertTrue(verifiedTargets(sky, producer = false).isEmpty())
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
            var next = 0
            val baseline = keys.associateWith { graph.targets(it)[offset]!! }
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
            println("GPU edges=$count graph=$build lookup=$warm single-map=$singleMap")
        }
    }
}
