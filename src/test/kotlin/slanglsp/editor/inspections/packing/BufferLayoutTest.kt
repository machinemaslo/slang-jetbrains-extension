package slanglsp.editor.inspections.packing

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class BufferLayoutTest {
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

    private fun calculate(source: String, target: PackingTarget): RecordLayout {
        val file = PackingFile(source)
        val types = PackingTypes(listOf(file), target)
        val layout = types.layouts("Sample").single()
        return layout.record(checkNotNull(types.fields(file.records.last(), layout)))
    }

    private fun compile(dir: Path, source: String, flags: List<String> = emptyList()): String {
        val server = Path.of(TestDependencies.slangd())
        val compiler = server.resolveSibling(server.fileName.toString().replace("slangd", "slangc"))
        dir.resolve("layout.slang").writeText(source)
        val log = dir.resolve("compiler.log")
        val process = ProcessBuilder(listOf(
            compiler.toAbsolutePath().toString(), "layout.slang", "-target", "spirv-asm",
            "-reflection-json", "layout.json", "-o", "layout.spv-asm",
        ) + flags).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), log.readText())
            return dir.resolve("layout.spv-asm").readText()
        } finally {
            process.destroyForcibly()
        }
    }
}
