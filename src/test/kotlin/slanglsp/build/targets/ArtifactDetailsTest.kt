package slanglsp.build.targets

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
    }
}
