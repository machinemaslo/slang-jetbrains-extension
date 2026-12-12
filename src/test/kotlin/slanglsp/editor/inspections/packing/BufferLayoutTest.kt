package slanglsp.editor.inspections.packing

import com.google.gson.JsonParser
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies

internal class BufferLayoutTest {
    /** Same finite input domain as the exhaustive optimizer oracle, checked against real codegen. */
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_PACKING_EXHAUSTIVE", matches = "1")
    fun checksAllFiveFieldLayoutsAgainstCodegen(@TempDir dir: Path) {
        val alphabet = listOf("float", "float3", "half3", "double")
        val member = Regex("""OpMemberDecorate %T(\d+)_\w+ (\d+) Offset (\d+)""")
        val array = Regex("""OpDecorate %_runtimearr_T(\d+)_\w+ ArrayStride (\d+)""")
        for ((layout, argument) in mapOf(
            BufferLayout.STD430 to "Std430DataLayout",
            BufferLayout.STD140 to "Std140DataLayout",
            BufferLayout.SCALAR to "ScalarDataLayout",
            BufferLayout.C to "CDataLayout",
            BufferLayout.DX to null,
        )) {
            for (batch in (0 until 1024).chunked(64)) {
                val source = buildString {
                    for (id in batch) {
                        val fields = List(5) { alphabet[(id shr (it * 2)) and 3] }
                        appendLine("struct T$id { ${fields.mapIndexed { i, t -> "$t m$i;" }.joinToString(" ")} };")
                        if (argument == null) appendLine("ConstantBuffer<T$id> b$id;")
                        else appendLine("RWStructuredBuffer<T$id, $argument> b$id;")
                    }
                    if (argument == null) appendLine("RWStructuredBuffer<float> results;")
                    appendLine("""[shader("compute")] [numthreads(1,1,1)] void main() {""")
                    for (id in batch) {
                        if (argument == null) appendLine("results[$id] = float(b$id.m0.x);")
                        else appendLine("b$id[0].m0 = 1;")
                    }
                    appendLine("}")
                }
                val flags = if (argument == null) listOf("-fvk-use-dx-layout") else emptyList()
                val assembly = compile(dir, source, flags)
                val offsets = member.findAll(assembly).associate {
                    (it.groupValues[1].toInt() to it.groupValues[2].toInt()) to it.groupValues[3].toLong()
                }
                val strides = array.findAll(assembly).associate {
                    it.groupValues[1].toInt() to it.groupValues[2].toLong()
                }
                val file = PackingFile(source)
                val types = PackingTypes(listOf(file), PackingTarget.DIRECTX)
                assertEquals(batch.size, file.records.size)
                for ((id, record) in batch.zip(file.records)) {
                    assertEquals(listOf(layout), types.layouts(record.qualified))
                    val actual = layout.record(checkNotNull(types.fields(record, layout)))
                    assertEquals(List(5) { offsets.getValue(id to it) }, actual.offsets, "$layout T$id")
                    if (argument != null) assertEquals(strides.getValue(id), actual.stride, "$layout T$id")
                }
            }
        }
    }

    @Test
    fun checksEveryPermutationOfTheSharedOrderRegressionInSpirv(@TempDir dir: Path) {
        val members = listOf("float3 a;", "float2 b;", "half c;", "half3 d;")
        val orders = mutableListOf<List<String>>()
        fun enumerate(prefix: List<String>) {
            if (prefix.size == members.size) orders.add(prefix)
            for (field in members) if (field !in prefix) enumerate(prefix + field)
        }
        enumerate(emptyList())
        val strides = listOf("Std430", "Scalar").map { layout ->
            val source = buildString {
                for ((i, order) in orders.withIndex()) {
                    appendLine("struct D$i { ${order.joinToString(" ")} };")
                    appendLine("RWStructuredBuffer<D$i, ${layout}DataLayout> buf$i;")
                }
                appendLine("""[shader("compute")] [numthreads(1,1,1)] void main() {""")
                for (i in orders.indices) appendLine("buf$i[0].a = 1;")
                appendLine("}")
            }
            val assembly = compile(dir, source)
            val strides = Regex("""OpDecorate %_runtimearr_D(\d+)_\w+ ArrayStride (\d+)""")
                .findAll(assembly).associate { it.groupValues[1].toInt() to it.groupValues[2].toLong() }
            val file = PackingFile(source)
            val types = PackingTypes(listOf(file))
            assertEquals(24, strides.size)
            for ((i, record) in file.records.withIndex()) {
                val rules = types.layouts(record.qualified).single()
                val fields = checkNotNull(types.fields(record, rules))
                assertEquals(strides.getValue(i), rules.record(fields).stride, "$layout ${orders[i]}")
            }
            strides
        }
        val viable = orders.indices.filter { strides[0].getValue(it) == 32L && strides[1].getValue(it) == 28L }
        assertEquals(5, viable.size)
        val source = "struct Data { ${members.joinToString(" ")} }; StructuredBuffer<Data> a; " +
            "StructuredBuffer<Data, ScalarDataLayout> b;"
        val file = PackingFile(source)
        val plan = StructPacking.plans(source, emptySet(), file, PackingTypes(listOf(file))).single()
        assertTrue(viable.any { orders[it].joinToString(" ") == plan.replacement })
    }

    @Test
    fun checksGeneratedRepackingsAgainstCompiledOffsetsAndStrides(@TempDir dir: Path) {
        val random = Random(9348)
        val numeric = listOf("float", "uint2", "float3", "float4", "float2x3", "uint3")
        for (layout in listOf("Std430", "Std140", "Scalar", "C")) {
            val fields = List(15) { i ->
                val type = numeric.random(random)
                val dimension = if (random.nextInt(4) == 0) "[2]" else ""
                "$type v$i$dimension;"
            }.joinToString(" ")
            val source = """
                struct Sample { float value; float3 vectorField; $fields };
                RWStructuredBuffer<Sample, ${layout}DataLayout> buf;
                [shader("compute")] [numthreads(1,1,1)] void main() { buf[0].value = 1; }
            """.trimIndent()
            val file = PackingFile(source)
            val types = PackingTypes(listOf(file))
            val plan = StructPacking.plans(source, emptySet(), file, types).singleOrNull()
            val variants = mutableListOf(source)
            if (plan != null) {
                assertTrue(plan.canRepack)
                variants.add(source.replaceRange(plan.members.startOffset, plan.members.endOffset, plan.replacement))
            }
            for (variant in variants) {
                val assembly = compile(dir, variant)
                val actual = calculate(variant, PackingTarget.VULKAN)
                val offsets = Regex("""OpMemberDecorate %Sample_\w+ \d+ Offset (\d+)""")
                    .findAll(assembly).map { it.groupValues[1].toLong() }.toList()
                val stride = Regex("""OpDecorate %_runtimearr_\w+ ArrayStride (\d+)""")
                    .findAll(assembly).single().groupValues[1].toLong()
                assertEquals(offsets, actual.offsets, variant)
                assertEquals(stride, actual.stride, variant)
                if (plan != null) {
                    val saving = plan.savings.single()
                    assertEquals(if (variant == source) saving.before else saving.after, stride, variant)
                }
            }
        }
    }

    private val declarations = """
        struct Inner { float g; uint16_t h; };
        struct Sample {
            bool a; uint8_t b; half3 c; float3 d[2]; Inner i[2]; float y;
            row_major half2x3 m; float z; column_major float2x3 n;
            float x; double2x3 t; uint8_t tail;
        };
    """.trimIndent()

    @Test
    fun matchesExplicitLayoutsInEmittedSpirv(@TempDir dir: Path) {
        // JSON reflection can describe the target default even for an explicit layout argument.
        for (name in listOf("Std430", "Std140", "C", "Scalar")) {
            val source = """
                $declarations
                RWStructuredBuffer<Sample, ${name}DataLayout> buf;
                [shader("compute")] [numthreads(1,1,1)] void main() { buf[0].z = 5; }
            """
            val assembly = compile(dir, source)
            val expected = Regex("""OpMemberDecorate %Sample_\w+ \d+ Offset (\d+)""")
                .findAll(assembly).map { it.groupValues[1].toLong() }.toList()
            val stride = Regex("""OpDecorate %_runtimearr_\w+ ArrayStride (\d+)""")
                .findAll(assembly).single().groupValues[1].toLong()
            val actual = calculate(source, PackingTarget.VULKAN)
            assertEquals(expected, actual.offsets, name)
            assertEquals(stride, actual.stride, name)
        }
    }

    @Test
    fun matchesReflectionForCompilerDefaults(@TempDir dir: Path) {
        for ((target, flags) in mapOf(
            PackingTarget.VULKAN to emptyList(),
            PackingTarget.SCALAR to listOf("-fvk-use-scalar-layout"),
            PackingTarget.C to listOf("-fvk-use-c-layout"),
            PackingTarget.DIRECTX to listOf("-fvk-use-dx-layout"),
        )) {
            for (buffer in listOf("ConstantBuffer", "StructuredBuffer")) {
                val source = """
                    $declarations
                    $buffer<Sample> buf;
                    [shader("compute")] [numthreads(1,1,1)] void main() {}
                """
                compile(dir, source, flags)
                val json = JsonParser.parseString(dir.resolve("layout.json").readText()).asJsonObject
                val resource = json["parameters"].asJsonArray.single().asJsonObject["type"].asJsonObject
                val type = (resource["resultType"] ?: resource["elementType"]).asJsonObject
                val offsets = type["fields"].asJsonArray.map { it.asJsonObject["binding"].asJsonObject["offset"].asLong }
                val size = type["sizes"].asJsonArray.first().asJsonObject
                val actual = calculate(source, target)
                assertEquals(offsets, actual.offsets, "$target $buffer")
                assertEquals(size["value"].asLong, actual.extent.size, "$target $buffer")
                assertEquals(size["alignment"].asInt, actual.extent.alignment, "$target $buffer")
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun matchesNativeDxilBufferOffsets(@TempDir dir: Path) {
        val sdk = Path.of(System.getenv("ProgramFiles(x86)"), "Windows Kits", "10", "bin")
        val dxc = sdk.takeIf { it.isDirectory() }?.listDirectoryEntries("10.*")
            ?.map { it.resolve("x64") }?.filter { it.resolve("dxcompiler.dll").isRegularFile() }?.maxOrNull()
        assumeTrue(dxc != null, "Windows SDK with DXC required")
        for (buffer in listOf("ConstantBuffer", "StructuredBuffer")) {
            val read = if (buffer == "ConstantBuffer") "buf" else "buf[0]"
            val source = """
                struct Sample { float2 a; float3 b; float c; };
                $buffer<Sample> buf;
                RWStructuredBuffer<float> outputValues;
                [shader("compute")] [numthreads(1,1,1)]
                void main() { outputValues[0] = $read.a.x + $read.b.x + $read.c; }
            """
            val assembly = compile(dir, source, listOf("-profile", "sm_6_0", "-dxc-path", dxc.toString()), "dxil-asm")
            val offsets = Regex("""\bfloat[23]?\s+\w+;\s*;\s*Offset:\s*(\d+)""")
                .findAll(assembly).map { it.groupValues[1].toLong() }.toList()
            assertEquals(calculate(source, PackingTarget.DIRECTX).offsets, offsets, buffer)
        }
    }

    private fun calculate(source: String, target: PackingTarget): RecordLayout {
        val file = PackingFile(source)
        val types = PackingTypes(listOf(file), target)
        val layout = types.layouts("Sample").single()
        return layout.record(checkNotNull(types.fields(file.records.last(), layout)))
    }

    private fun compile(
        dir: Path,
        source: String,
        flags: List<String> = emptyList(),
        target: String = "spirv-asm",
    ): String {
        val server = Path.of(TestDependencies.slangd())
        val compiler = server.resolveSibling(server.fileName.toString().replace("slangd", "slangc"))
        dir.resolve("layout.slang").writeText(source)
        val log = dir.resolve("compiler.log")
        val process = ProcessBuilder(listOf(
            compiler.toAbsolutePath().toString(), "layout.slang", "-target", target, "-entry", "main",
            "-reflection-json", "layout.json", "-o", "layout.asm",
        ) + flags).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), log.readText())
            return dir.resolve("layout.asm").readText()
        } finally {
            process.destroyForcibly()
        }
    }
}
