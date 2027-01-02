package slanglsp.build.targets

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message

@Tag("fast")
internal class ArtifactDetailsTest {
    @Test
    fun binaryCapabilitiesAndPaddedExtensionStrings() {
        val words = intArrayOf(
            0x07230203, 0x10600, 0, 2, 0,
            0x20011, 1, 0x20011, 9,
            0x3000a, 0x5f565053, 0x005a5958,
            0x3000e, 0, 1,
        )
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val bytes = ByteBuffer.allocate(words.size * 4).order(order)
            bytes.asIntBuffer().put(words)
            assertEquals(
                setOf("OpCapability" to "1", "OpCapability" to "9", "OpExtension" to "SPV_XYZ"),
                binaryDeclarations(bytes.array()),
            )
            assertNull(binaryDeclarations(bytes.array().copyOf(46)))
            bytes.putInt(44, 0x415a5958)
            assertNull(binaryDeclarations(bytes.array()))
        }
    }

    @Test
    fun onlyReportsCompleteDirectivesFromTheSelectedFormat(@TempDir root: Path) {
        val file = root.resolve("shader")
        assertNull(artifactDetails(file, "metallib"))
        fun details(target: String, text: String) = artifactDetails(Files.writeString(file, text), target)

        val wgsl = "requires immediate_address_space;\r\nenable f16;\r\n@compute\n"
        assertEquals(message("build.output.wgsl.directives", "requires immediate_address_space; enable f16;"), details("wgsl", wgsl))
        assertNull(details("metal", wgsl))
        assertNull(details("wgsl", "// requires disguised;\n"))
        assertNull(details("wgsl", "enable f16;\n".repeat(9)))
        assertNull(details("wgsl", " ".repeat(4090) + wgsl))
        assertNull(details("ptx", ".version 8.8\n.target sm_75"))
        assertNull(details("ptx", "// .version 8.8\n.target sm_75\n"))
        assertNull(details("llvm-shader-ir", "target triple = \"a\"\ntarget triple = \"b\"\n"))
        assertNull(details("metallib", "MTLB"))
        val declarations = "OpCapability Shader\nOpExtension \"SPV_KHR_ray_query\"\nOpMemoryModel Logical GLSL450\n"
        assertEquals(
            message("build.output.spirv.requirements", "OpCapability Shader, OpExtension SPV_KHR_ray_query"),
            details("spirv-asm", declarations),
        )
        assertNull(details("spirv", declarations))
    }
}
