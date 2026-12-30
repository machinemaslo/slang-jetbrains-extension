package slanglsp.build.targets

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.build.downstreamCompiler

internal class DxbcCompilerReportTest {
    @Test
    fun shaderModelFiveIsRequiredForBinaryAndAssembly() {
        assertEquals(listOf("sm_5_0"), ShaderOutput.DXBC.profiles)
        for (id in listOf("dxbc-asm", "dxbc-assembly")) {
            assertEquals(ShaderOutput.DXBC.profiles, checkNotNull(shaderOutput(id)).profiles, id)
        }
    }

    @Test
    fun rejectsMissingAmbiguousAndUnusableReports(@TempDir root: Path) {
        val file = Files.createFile(root.resolve("candidate"))
        for (trace in listOf(
            "dxc path: $file",
            "fxc path: not found",
            "fxc path: not available",
            "fxc path: relative",
            "fxc path: $file\u0000",
            "fxc path: $root",
            "fxc path: ${root.resolve("absent")}",
            "fxc path: $file\nfxc path: $file",
        )) {
            assertNull(downstreamCompiler(trace, "dxbc"), trace)
        }
    }

    @Test
    fun tracksTheReportedFileAcrossChangesAndRemoval(@TempDir root: Path) {
        val file = Files.writeString(root.resolve("compiler candidate"), "initial")
        val trace = "fxc path: $file\r\n"
        val report = checkNotNull(downstreamCompiler(trace, "dxbc"))
        assertEquals(file, report.path)
        assertTrue(report.current())
        assertFalse(report.predates(report.compiler.modified))
        assertNull(report.validatorPath)

        Files.writeString(file, "replacement")
        assertFalse(report.current())
        val replacement = checkNotNull(downstreamCompiler(trace, "dxbc"))
        Files.delete(file)
        assertFalse(replacement.current())
    }
}
