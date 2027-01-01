package slanglsp.build.requirements

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Tag("fast")
internal class TargetRequirementsTest {
    private val config = checkNotNull(
        parseTargetRequirements(
            """
            {
              "wgsl": {"enable": ["f16"], "requires": []},
              "ptx": {".target": ["sm_90"]},
              "llvm-shader-ir": {"target triple": ["aarch64-apple-macosx"]},
              "spirv": {"OpCapability": ["1"], "OpExtension": []},
              "spirv-asm": {"OpCapability": ["Shader"]}
            }
            """.trimIndent(),
        ),
    )

    @Test
    fun rejectsTheWholeFileOnInvalidOrAmbiguousRules() {
        val valid = """{"wgsl":{"enable":["f16"]}}"""
        val many = (0..256).joinToString { "\"feature$it\"" }
        for (text in listOf(
            "", "{}", "[]", valid + valid, "$valid // comment", valid + " ".repeat(MAX_REQUIREMENTS_BYTES),
            """{"wgsl":{}, "unknown":{}}""",
            """{"wgsl":{"enable":[], "enable":["f16"]}}""",
            """{"wgsl":{"enable":[]}, "wgsl":{"requires":[]}}""",
            """{"wgsl":{"enable":["f16", "f16"]}}""",
            """{"wgsl":{"enable":[$many]}}""",
            """{"wgsl":{"enable":["f16",]}}""",
            """{"wgsl":{"enable":null}}""",
            """{"wgsl":{"enable":[{}]}}""",
            """{"wgsl":{"enable":[]}, "ptx":{".target":["sm_*"]}}""",
            """{"ptx":{"enable":[]}}""",
            """{"spirv":{"OpCapability":[1]}}""",
            """{"spirv":{"OpExtension":["SPV_../path"]}}""",
        )) {
            assertNull(parseTargetRequirements(text), text.take(120))
        }
    }

    @Test
    fun wgslChecksDistinctDirectivesAndSkipsComments(@TempDir root: Path) = runBlocking(Dispatchers.IO) {
        val file = root.resolve("out")
        val source = """
            /* /* */ enable hidden; */
            // requires fake;
            enable f16, /* another */ subgroups,;
            diagnostic(off, derivative_uniformity);
            requires
                immediate_address_space;
            enable subgroups;
            @compute @workgroup_size(1) fn main() {}
        """.trimIndent()
        Files.writeString(file, source)
        assertEquals(
            listOf(
                RequirementDiagnostic("wgsl", "enable", "subgroups"),
                RequirementDiagnostic("wgsl", "requires", "immediate_address_space"),
            ),
            config.check(file, "wgsl"),
        )
        assertEquals(emptyList<RequirementDiagnostic>(), config.check(file, "metal"))
        assertEquals(emptyList<RequirementDiagnostic>(), config.check(file, "ptx"))
        Files.writeString(file, "enable f16; requires incomplete")
        assertEquals(emptyList<RequirementDiagnostic>(), config.check(file, "wgsl"))
    }

    @Test
    fun onlyChecksExplicitArchitectureAndTriple(@TempDir root: Path) = runBlocking(Dispatchers.IO) {
        val file = root.resolve("output")
        fun checkText(target: String, text: String) = config.check(Files.writeString(file, text), target)

        assertEquals(emptyList<RequirementDiagnostic>(), config.check(file, "ptx"))
        assertEquals(emptyList<RequirementDiagnostic>(), checkText("ptx", ".version 8.8\n.target sm_90"))
        assertEquals(emptyList<RequirementDiagnostic>(), checkText("ptx", "// .target sm_75"))
        assertEquals(
            listOf(RequirementDiagnostic("ptx", ".target", "sm_90a")),
            checkText("ptx", ".version 8.8\r\n.target sm_90a, texmode_independent // sm_90"),
        )
        val triple = """target triple = "x86_64-pc-linux-gnu""""
        assertEquals(
            listOf(RequirementDiagnostic("llvm-shader-ir", "target triple", "x86_64-pc-linux-gnu")),
            checkText("llvm-shader-ir", "; $triple\n$triple"),
        )
        assertEquals(emptyList<RequirementDiagnostic>(), checkText("llvm-shader-ir", "$triple\n$triple"))
        assertEquals(emptyList<RequirementDiagnostic>(), checkText("llvm-shader-ir", " ".repeat(65536) + triple))
    }

    @Test
    fun assemblyUsesNamesAndLeavesOmittedFieldsUnrestricted(@TempDir root: Path) = runBlocking(Dispatchers.IO) {
        val text = """
            ; OpCapability Int64
            OpCapability Shader
            OpCapability Float16
            OpExtension "SPV_KHR_16bit_storage"
            OpMemoryModel Logical GLSL450
        """.trimIndent()
        val path = Files.writeString(root.resolve("out"), text)
        assertEquals(
            listOf(RequirementDiagnostic("spirv-asm", "OpCapability", "Float16")),
            config.check(path, "spirv-assembly"),
        )
    }

    @Test
    fun binaryChecksNumericCapabilitiesAndPaddedExtensionStrings(@TempDir root: Path) = runBlocking(Dispatchers.IO) {
        val file = root.resolve("out")
        val words = intArrayOf(
            0x07230203, 0x10600, 0, 2, 0,
            0x20011, 1,
            0x20011, 9,
            0x3000a, 0x5f565053, 0x005a5958, // SPV_XYZ
            0x3000e, 0, 1,
        )
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val bytes = ByteBuffer.allocate(words.size * 4).order(order)
            bytes.asIntBuffer().put(words)
            Files.write(file, bytes.array())
            assertEquals(
                listOf(
                    RequirementDiagnostic("spirv", "OpCapability", "9"),
                    RequirementDiagnostic("spirv", "OpExtension", "SPV_XYZ"),
                ),
                config.check(file, "spirv"),
            )
            Files.write(file, bytes.array().copyOf(46))
            assertEquals(emptyList<RequirementDiagnostic>(), config.check(file, "spirv"))
            bytes.putInt(44, 0x415a5958)
            Files.write(file, bytes.array())
            assertEquals(emptyList<RequirementDiagnostic>(), config.check(file, "spirv"))
        }
    }
}
