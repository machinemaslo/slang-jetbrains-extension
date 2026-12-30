package slanglsp.editor.inspections

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionEP
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.analysis.sourceDigest
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.RuntimeSource
import slanglsp.gpu.runtime.ShaderSource
import slanglsp.gpu.runtime.ShaderWorkspace
import slanglsp.gpu.runtime.bufferPairs
import slanglsp.gpu.runtime.runtimeFragment
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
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

@Tag("gpu")
@Tag("platform")
internal class BufferCompatibilityInspectionTest {
    private val writer = """
        struct Output { uint id; float weight; };
        [[vk::binding(0, 0)]] RWStructuredBuffer<Output> records;
        [shader("compute")] void produce() { records[0].id = 1; }
    """.trimIndent()
    private val reader = """
        struct Input { float value; float weight; };
        [[vk::binding(1, 0)]] StructuredBuffer<Input> items;
        [shader("fragment")] float consume() : SV_Target { return items[0].value; }
    """.trimIndent()
    private val output = Binding(
        "storage", "records", 0, 0, stride = 8, resourceKind = "Buffer", resourceType = "RWStructuredBuffer",
        fields = listOf(BufferField("id", 0, "UInt"), BufferField("weight", 4, "Float")),
        offsets = mapOf("id" to 0L, "weight" to 4L), ranges = listOf(Region(size = 4)),
    )
    private val input = output.copy(
        name = "items", slot = 1, resourceType = "StructuredBuffer",
        fields = listOf(BufferField("value", 0, "Float"), BufferField("weight", 4, "Float")),
        offsets = mapOf("value" to 0L, "weight" to 4L),
    )
    private val consumer = LightVirtualFile("reader.slang", reader)

    private fun snapshot(
        binding: Binding = input,
        file: VirtualFile = consumer,
        producerText: String = writer,
        visible: Long = 7,
        readOffset: Long = 32,
        writes: Binding = output,
    ): RuntimeSnapshot {
        val producer = LightVirtualFile("writer.slang", producerText)
        val compute = ShaderModule(
            encoding = "SPIRV", stage = "Compute", entry = "produce", bindings = listOf(writes),
            sources = listOf(DebugSource(producer.path, sourceDigest(writer))),
        )
        val pixel = ShaderModule(
            encoding = "SPIRV", stage = "Pixel", entry = "consume", bindings = listOf(binding),
            sources = listOf(DebugSource(file.path, sourceDigest(reader))),
        )
        val write = ResourceAccess(
            "buffer42", AccessMode.WRITE, "CS_RWResource", shader = "c", space = 0, slot = 0,
            partial = true, region = Region(offset = 32, size = 64),
        )
        val read = write.copy(
            mode = AccessMode.READ, evidence = "PS_RWResource", shader = "p", slot = 1,
            partial = false, region = Region(offset = readOffset, size = 32),
        )
        val frame = FrameAnalysis(
            shaders = mapOf("c" to compute, "p" to pixel),
            resources = listOf(GpuResource("buffer42", "Buffer", size = 128)),
            events = listOf(
                FrameEvent(7, accesses = listOf(write), shaders = listOf("c"), singleGroup = true),
                FrameEvent(9, accesses = listOf(read), shaders = listOf("p"), visibleDispatch = visible),
                FrameEvent(10, accesses = listOf(read), shaders = listOf("p"), visibleDispatch = visible),
            ),
        )
        val capture = CaptureMetadata(
            CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
            null, null, 0, 3, setOf("Compute", "Pixel"), true, frame,
        )
        val workspace = ShaderWorkspace(mapOf(producer.path to producerText, file.path to reader), "config")
        val sources = mapOf(
            producer.path to RuntimeSource(producer, ShaderSource(producer.path, producerText)),
            file.path to RuntimeSource(file, ShaderSource(file.path, reader)),
        )
        val fragment = runtimeFragment("test.rdc", 0, ResourceVersions(capture, workspace, "config"), sources)
        return RuntimeSnapshot(mapOf("test.rdc" to fragment))
    }

    private fun RuntimeSnapshot.problems(text: String = reader) = buildList {
        bufferPairs(consumer.path, text) { pair -> add(pair.problem()) }
    }

    private fun expected(detail: String) = message(
        "gpu.bufferPair.problem", "test.rdc", "buffer42", "32", "35", "produce", "records", "7",
        "consume", "items", "9", detail,
    )

    @Test
    fun reportsOnlyTheFirstVerifiedReadAtTheConsumerIdentifier() {
        val fixture = NativeServerSupport.isolatedFixture("BufferPairInspection")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val extension = LocalInspectionEP.LOCAL_INSPECTION.extensionList.single {
                    it.shortName == "SlangBufferCompatibility"
                }
                assertTrue(extension.instantiateTool() is BufferCompatibilityInspection)
                val file = fixture.configureByText("reader.slang", reader)
                val holder = ProblemsHolder(InspectionManager.getInstance(file.project), file, true)
                inspectBufferPairs(snapshot(file = file.virtualFile), holder)
                val descriptor = holder.resultsArray.single()
                assertEquals(reader.indexOf("items"), descriptor.psiElement.textOffset)
                assertEquals("items", descriptor.psiElement.text)
                assertEquals(
                    expected(message("gpu.bufferPair.type", "id", "uint", "value", "float")),
                    descriptor.descriptionTemplate,
                )
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun distinguishesStrideAndDisplacedFieldsFromSimpleRenames() {
        assertEquals(
            expected(message("gpu.bufferPair.stride", "8", "16")),
            snapshot(input.copy(stride = 16)).problems().single(),
        )
        val reordered = input.copy(
            fields = listOf(BufferField("weight", 0, "UInt"), BufferField("value", 4, "Float")),
            offsets = mapOf("weight" to 0L, "value" to 4L),
        )
        assertEquals(
            expected(message("gpu.bufferPair.offset", "weight", "4", "0", "id")),
            snapshot(reordered).problems().single(),
        )
        val renamed = input.copy(fields = listOf(BufferField("value", 0, "UInt"), BufferField("weight", 4, "UInt")))
        assertTrue(snapshot(renamed).problems().isEmpty())
    }

    @Test
    fun rejectsStaleEitherSideUnverifiedReadsAndUnreliableReflection() {
        assertTrue(snapshot().problems("$reader\n// edited").isEmpty())
        assertTrue(snapshot(producerText = "$writer\n// edited").problems().isEmpty())
        assertTrue(snapshot(visible = -1).problems().isEmpty())
        assertTrue(snapshot(input.copy(resourceType = "ByteAddressBuffer")).problems().isEmpty())
        assertTrue(snapshot(input.copy(fields = input.fields + BufferField("overlap", 0, "UInt"))).problems().isEmpty())
        assertTrue(snapshot(input.copy(ranges = listOf(Region(offset = 4, size = 4)))).problems().isEmpty())
        val shifted = output.copy(ranges = listOf(Region(offset = 8, size = 4)))
        assertTrue(snapshot(readOffset = 40, writes = shifted).problems().isEmpty())
        assertTrue(snapshot().retaining(emptyMap()).problems().isEmpty())
    }
}
