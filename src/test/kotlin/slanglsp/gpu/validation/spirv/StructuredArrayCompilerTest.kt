package slanglsp.gpu.validation.spirv

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.compiler.Compiler
import slanglsp.compiler.siblingCompiler
import slanglsp.gpu.validation.PipelineEntry
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.buffers.BufferDifference
import slanglsp.gpu.validation.shaderType
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.Region

internal class StructuredArrayCompilerTest {
    private fun compile(directory: Path, name: String, declarations: String) =
        compileStage(directory, name, "compute", """
            $declarations
            StructuredBuffer<Data> src;
            RWStructuredBuffer<Data> dst;
            [numthreads(1,1,1)] void main() { dst[0] = src[0]; }
        """.trimIndent())

    private fun compileStage(directory: Path, name: String, stage: String, text: String): CompiledInterface {
        val compiler = Compiler.siblingCompiler(Path.of(TestDependencies.slangd()))
        val source = Files.writeString(directory.resolve("$name.slang"), text)
        val output = directory.resolve("$name.spv")
        val process = ProcessBuilder(
            compiler.toString(), source.toString(), "-target", "spirv", "-profile", "spirv_1_5",
            "-entry", "main", "-stage", stage, "-o", output.toString(),
        ).inheritIO().start()
        try {
            check(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }

        return checkNotNull(compiledInterface(Files.readAllBytes(output), "main", stage))
    }

    @Test
    fun comparesArrayAndMatrixLocationsAndNarrowIntegers(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val fields = """
            struct V {
                [[vk::location(0)]] float2 uv[2] : TEXCOORD0;
                [[vk::location(3)]] float2x3 m[2] : TEXCOORD3;
                [[vk::location(10)]] nointerpolation vector<int16_t,2> a : TEXCOORD10;
                [[vk::location(11)]] nointerpolation uint16_t b : TEXCOORD11;
            };
        """.trimIndent()
        val vertex = compileStage(directory, "vs", "vertex", """
            $fields
            [shader("vertex")] V main(out float4 pos : SV_Position) {
                pos = float4(1);
                return (V)0;
            }
        """.trimIndent())
        fun fragment(declarations: String) = compileStage(directory, "ps", "fragment", """
            $declarations
            [shader("fragment")] float4 main(V v) : SV_Target {
                return float4(v.uv[1], float(v.a.x), float(v.b)) + v.m[1][1][1];
            }
        """.trimIndent()).inputs

        val outputs = vertex.outputs
        fun type(slot: Long): String {
            val field = checkNotNull(outputs[slot])
            return shaderType(field.type, field.components)
        }
        assertEquals("float2", type(1))
        assertNull(outputs[2])
        for (slot in 3L..8L) assertEquals("float2", type(slot))
        assertNull(outputs[9])
        assertEquals("vector<int16_t, 2>", type(10))
        assertEquals("uint16_t", type(11))
        assertNull(fragment(fields).firstConflict(outputs))
        fun conflict(from: String, to: String) = fragment(fields.replace(from, to)).firstConflict(outputs)?.slot
        assertEquals(2L, conflict("uv[2]", "uv[3]"))
        assertEquals(3L, conflict("float2x3", "float3x3"))
        assertEquals(10L, conflict("vector<int16_t", "vector<uint16_t"))
        assertEquals(11L, conflict("uint16_t b", "uint b"))
    }

    @Test
    fun preservesIndependentStageAndBindingEvidence(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val vertex = compileStage(directory, "vs", "vertex", """
            struct Data { float scale; uint tint; };
            [[vk::push_constant]] ConstantBuffer<Data> config;
            [[vk::binding(3,2)]] Texture2D<float4> tex[3];
            struct Out {
                float4 pos : SV_Position;
                [[vk::location(0)]] half2 uv : TEXCOORD0;
                [[vk::location(1)]] double3 wide : TEXCOORD1;
                [[vk::location(3)]] float2 value : TEXCOORD3;
            };
            [shader("vertex")] Out main() {
                Out o;
                o.pos = tex[1].Load(int3(0)) * config.scale;
                o.uv = half2(1);
                o.wide = double3(1);
                o.value = float2(config.tint);
                return o;
            }
        """.trimIndent())
        val half = checkNotNull(vertex.outputs[0])
        assertEquals("half2", shaderType(half.type, half.components))
        assertNull(vertex.outputs[1])
        assertEquals("Float", vertex.outputs[3]?.type)
        assertEquals(3L, vertex.descriptors.values.single()?.count)

        val link = PipelineLink("draw", PipelineEntry("vs.slang", "main"), PipelineEntry("ps.slang", "main"))
        fun problems(
            uv: String = "half2",
            slot: Int = 3,
            value: String = "float2",
            fields: String = "float scale; uint tint;",
            texture: Boolean = true,
        ): List<String> {
            val resource = if (texture) "Texture2D<float4>" else "StructuredBuffer<float4>"
            val load = if (texture) "tex[1].Load(int3(0))" else "tex[1][0]"
            val fragment = compileStage(directory, "ps", "fragment", """
                struct Data { $fields };
                [[vk::push_constant]] ConstantBuffer<Data> config;
                [[vk::binding(3,2)]] $resource tex[2];
                [shader("fragment")] float4 main(
                    [[vk::location(0)]] $uv uv : TEXCOORD0,
                    [[vk::location($slot)]] $value value : TEXCOORD3
                ) : SV_Target {
                    return $load * float(config.scale) + float4(float2(uv), value.xy);
                }
            """.trimIndent())
            return link.problems(vertex, fragment)
        }

        assertEquals(emptyList<String>(), problems())
        assertEquals(emptyList<String>(), problems(slot = 2, fields = "[[vk::offset(16)]] uint scale;"))
        assertEquals(1, problems(slot = 4).size)
        assertEquals(1, problems(uv = "float2").size)
        assertEquals(1, problems(value = "float3").size)
        assertEquals(1, problems(texture = false).size)
        assertEquals(1, problems(fields = "uint scale; uint tint;").size)
        assertEquals(1, problems(fields = "uint tint; float scale;").size)
    }

    @Test
    fun comparesMatrixCoordinatesAlongsideNestedArrays(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        fun layout(order: String) = compile(directory, order, """
            struct Inner { float x; row_major float2x3 m; float a[2]; };
            struct Data { uint id; Inner i; $order float3x3 n; };
        """.trimIndent())

        val rows = layout("row_major")
        val columns = layout("column_major")
        val writer = checkNotNull(rows.record("dst"))
        assertEquals(128L, writer.stride)
        assertNull(writer.difference(checkNotNull(rows.record("src"))))
        val binding = rows.descriptors.values.filterNotNull().single { it.name == "src" }
        assertEquals(16L, binding.offsets["i.x"])
        assertEquals(56L, binding.offsets["i.m[1][2]"])
        assertEquals(
            BufferField("i.a", 64, "Float", elements = 2, arrayStride = 4),
            binding.fields.single { it.name == "i.a" },
        )
        val mismatch = writer.difference(checkNotNull(columns.record("src"))) as BufferDifference.Offset
        assertEquals("n[0][1]", mismatch.reader.name)
        assertEquals(84, mismatch.writer.offset)
        assertEquals(96, mismatch.reader.offset)
        assertEquals("n[1][0]", mismatch.actual)
    }

    @Test
    fun distinguishesRepeatedNestedRecords(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        fun layout(name: String, fields: String) = compile(directory, name, """
            struct Inner { float x; float y; };
            struct Data { $fields };
        """.trimIndent())

        val writer = checkNotNull(layout("forward", "Inner a; Inner b;").record("dst"))
        val reader = checkNotNull(layout("reversed", "Inner b; Inner a;").record("src"))
        val mismatch = writer.difference(reader) as BufferDifference.Offset
        assertEquals("b.x", mismatch.reader.name)
        assertEquals(8, mismatch.writer.offset)
        assertEquals(0, mismatch.reader.offset)
        assertEquals("a.x", mismatch.actual)
    }

    @Test
    fun resolvesIndexedFieldsAndNestedArraysWithinRecordArrays(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        fun layout(name: String, fields: String) = compile(directory, name, """
            struct Inner { $fields float2 a[2]; };
            struct Data { uint id; Inner i[2]; uint tail; };
        """.trimIndent())

        val module = layout("forward", "float x; float y;")
        val writer = checkNotNull(module.record("dst"))
        assertEquals(64L, writer.stride)
        assertNull(writer.difference(checkNotNull(module.record("src"))))
        val binding = module.descriptors.values.filterNotNull().single { it.name == "src" }
        assertEquals(8L, binding.offsets["i[0].x"])
        assertEquals(56L, binding.offsets["tail"])
        assertEquals(
            BufferField("i[1].a", 40, "Float", columns = 2, elements = 2, arrayStride = 8),
            binding.fields.single { it.name == "i[1].a" },
        )

        val reader = checkNotNull(layout("reverse", "float y; float x;").record("src"))
        val mismatch = writer.difference(reader, Region(offset = 32, size = 4)) as BufferDifference.Offset
        assertEquals("i[1].y", mismatch.reader.name)
        assertEquals(36, mismatch.writer.offset)
        assertEquals("i[1].x", mismatch.actual)
    }

    @Test
    fun decodesSlangArrayWrappersAndExplicitOffsets(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val module = compile(directory, "arrays", "struct Data { float a[3]; [[vk::offset(32)]] float3 b[2]; uint c; };")
        val writer = checkNotNull(module.record("dst"))
        val reader = checkNotNull(module.record("src"))
        assertEquals(80L, writer.stride)
        assertNull(writer.difference(reader))
        val binding = module.descriptors.values.single { it?.name == "src" }
        assertEquals(
            listOf(
                BufferField("a", 0, "Float", elements = 3, arrayStride = 4),
                BufferField("b", 32, "Float", columns = 3, elements = 2, arrayStride = 16),
                BufferField("c", 64, "UInt"),
            ),
            checkNotNull(binding).fields,
        )
    }
}
