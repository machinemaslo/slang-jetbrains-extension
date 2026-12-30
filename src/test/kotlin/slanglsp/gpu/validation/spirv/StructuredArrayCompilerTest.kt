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
import slanglsp.gpu.validation.buffers.BufferDifference
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.Region

internal class StructuredArrayCompilerTest {
    private fun compile(directory: Path, name: String, declarations: String): CompiledInterface {
        val compiler = Compiler.siblingCompiler(Path.of(TestDependencies.slangd()))
        val source = Files.writeString(directory.resolve("$name.slang"), """
            $declarations
            StructuredBuffer<Data> src;
            RWStructuredBuffer<Data> dst;
            [numthreads(1,1,1)] void main() { dst[0] = src[0]; }
        """.trimIndent())
        val output = directory.resolve("$name.spv")
        val process = ProcessBuilder(
            compiler.toString(), source.toString(), "-target", "spirv", "-profile", "spirv_1_5",
            "-entry", "main", "-stage", "compute", "-o", output.toString(),
        ).inheritIO().start()
        try {
            check(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }

        return checkNotNull(compiledInterface(Files.readAllBytes(output), "main", "compute"))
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
