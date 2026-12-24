package slanglsp.gpu.connections

import slanglsp.analysis.sourceDigest
import slanglsp.gpu.model.Link
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

internal abstract class ResourceFixture {
    protected val producer = """
        struct Colors { float4 color : SV_Target0; float4 glow : SV_Target1; };
        [shader("fragment")] func draw() -> Colors { return Colors(float4(1), float4(2)); }
    """.trimIndent()

    protected val consumer = """
        [[vk::binding(1, 2)]] Texture2D<float4> bloom;
        [shader("fragment")] float4 post() : SV_Target { return bloom.Load(int3(0)); }
    """.trimIndent()

    protected fun trace(p: String = "shade.slang", c: String = "post.slang") =
        "slang-gpu-v1\nstore\timage3\t$p\tdraw\t${sourceDigest(producer)}\t-1\t1\n" +
            "sample\timage3\t$c\tpost\t${sourceDigest(consumer)}\t2\t1\n"
}

@Tag("fast")
@Tag("gpu")
internal class ResourceGraphTest : ResourceFixture() {
    @Test
    fun updatesOnlyAffectedRoutesAndPreservesDeclarationIdentity() {
        val files = buildMap {
            for (name in listOf("first", "second")) {
                put("$name/shade.slang", shaderFacts(producer))
                put("$name/post.slang", shaderFacts(consumer))
                put("$name/frame", traceFacts(trace()))
            }
        }
        val initial = ResourceGraph(files)
        assertEquals(files.keys.filterTo(mutableSetOf()) { it.endsWith(".slang") }, initial.linkedPaths)
        val path = "first/shade.slang"
        val key = checkNotNull(initial.declaration(path, producer.indexOf("glow"))).key
        val prefix = "// 🔆\n"
        val edit = ResourceGraph(mapOf(path to shaderFacts(prefix + producer)), previous = initial)
        assertEquals(key, checkNotNull(edit.declaration(path, producer.indexOf("glow") + prefix.length)).key)
        assertTrue(edit.targets(path).isEmpty())
        assertTrue(edit.targets("first/post.slang").isEmpty())
        assertEquals(1, edit.joins)
        assertSame(initial.targets("second/post.slang"), edit.targets("second/post.slang"))
        val undo = ResourceGraph(mapOf(path to shaderFacts(producer)), previous = edit)
        assertEquals(initial.targets(path), undo.targets(path))
        val unchanged = ResourceGraph(mapOf(path to shaderFacts(producer)), previous = undo)
        assertEquals(0, unchanged.joins)
        val deleted = ResourceGraph(mapOf("first/frame" to emptyList()), previous = undo)
        assertEquals(setOf("second/shade.slang", "second/post.slang"), deleted.linkedPaths)
        assertTrue(deleted.targets("first/post.slang").isEmpty())
        assertTrue(deleted.targets(path).isEmpty())
    }

    @Test
    fun requiresExactTraceIdentityAndAnActualRead() {
        val unused = checkNotNull(javaClass.getResource("/gpu/texture/unused.slang")).readText()
        assertTrue(shaderFacts(unused).isEmpty())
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
        val shade = "screen::create(d,p,l,shaders::Shade,2);"
        val shaders = mapOf("shade.slang" to shaderFacts(producer), "post.slang" to shaderFacts(consumer))
        fun build(code: String) = ResourceGraph(shaders + mapOf(
            "renderer/frame.cpp" to hostFacts(code),
            "renderer/post.cpp" to hostFacts(pipeline),
            "renderer/shade.cpp" to hostFacts(shade),
        ))
        fun graph(code: String): Map<Int, Set<Link>> = build(code).targets("shade.slang")
        val original = build(host)
        val shifted = ResourceGraph(mapOf("post.slang" to shaderFacts(" $consumer")), previous = original)
        assertEquals(0, shifted.joins)
        assertEquals(consumer.indexOf("bloom") + 1, shifted.targets("post.slang").keys.single())
        val duplicate = ResourceGraph(mapOf("other/post.slang" to shaderFacts(consumer)), previous = shifted)
        assertTrue(duplicate.targets("shade.slang").isEmpty())
        assertTrue(duplicate.targets("post.slang").isEmpty())
        val restored = ResourceGraph(mapOf("other/post.slang" to emptyList()), previous = duplicate)
        assertEquals(shifted.targets("shade.slang"), restored.targets("shade.slang"))
        val link = graph(host).getValue(producer.indexOf("glow")).single()
        assertFalse(link.verified)
        assertEquals("radiance", link.view)
        assertEquals("bloom", link.target.fact.name)
        val local = ResourceGraph(shaders + ("renderer/full.cpp" to hostFacts("$host\n$pipeline\n$shade")))
        assertEquals("bloom", local.targets("shade.slang").values.single().single().target.fact.name)
        assertTrue("post.slang" in original.incident("renderer/shade.cpp", ""))
        val removed = ResourceGraph(mapOf("renderer/shade.cpp" to emptyList()), previous = original)
        assertTrue(removed.targets("post.slang").isEmpty())
        val separate = ResourceGraph(mapOf("other/shade.cpp" to hostFacts(shade)), previous = removed)
        assertTrue(separate.targets("shade.slang").isEmpty())
        val restoredGroup = ResourceGraph(mapOf("renderer/shade.cpp" to hostFacts(shade)), previous = separate)
        assertEquals(original.targets("post.slang"), restoredGroup.targets("post.slang"))
        val ambiguous = ResourceGraph(mapOf("renderer/second.cpp" to hostFacts(pipeline)), previous = restoredGroup)
        assertTrue(ambiguous.targets("shade.slang").isEmpty())
        assertTrue(ambiguous.targets("post.slang").isEmpty())
        assertTrue(graph(host.replace("sets.b", "other.b")).isEmpty())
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
}
