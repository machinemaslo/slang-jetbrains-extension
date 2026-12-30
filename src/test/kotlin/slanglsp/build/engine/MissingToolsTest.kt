package slanglsp.build.engine

import com.intellij.execution.process.ProcessOutput
import com.intellij.testFramework.LightVirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message

internal class MissingToolsTest {
    private fun build(vararg lines: String) = shaderBuildResult(
        ProcessOutput("", lines.joinToString("\n"), 2, false, false),
    ) { name, _, column, _, end ->
        DiagnosticLocation(name.takeIf { it.isNotEmpty() }?.let { LightVirtualFile(it) }, column, end)
    }

    private fun load(tool: String) =
        "E00100\terror\t\t0\t0\t0\t0\tfailed to load downstream compiler '$tool'"

    private fun library(name: String) =
        "E99996\tnote\t\t0\t0\t0\t0\tfailed to load dynamic library '$name'"

    private fun missing(tool: String) =
        "E52002\terror\t\t0\t0\t0\t0\tpass-through compiler not found\n" +
            "E52002\tspan\t\t0\t0\t0\t0\tcould not find a suitable pass-through compiler for '$tool'."

    @Test
    fun missingDirectXCompilersProduceOneBuildErrorWithoutSourceWarnings() {
        val dxil = build("dxc path: not found", missing("dxc"))
        val dxbc = build(load("fxc"), missing("fxc"))
        val cases = listOf(
            dxil to message("build.engine.missing.dxc"),
            dxbc to message("build.engine.missing.fxc"),
        )
        for ((result, remedy) in cases) {
            assertFalse(result.success)
            assertTrue(result.unavailable)
            val issue = result.diagnostics.single()
            assertTrue(issue.error)
            assertNull(issue.file)
            assertEquals(remedy, issue.message)
            assertEquals("[${issue.code}] $remedy", result.log)
        }
    }

    @Test
    fun hidesBackendPathProbesAndKeepsActionableFailures() {
        for (tool in listOf("nvrtc", "metal", "llvm")) {
            val result = build("$tool path: not found", missing(tool))
            assertTrue(result.unavailable)
            assertEquals("[E52002] ${message("build.engine.missing.$tool")}", result.log)
        }
    }

    @Test
    fun retainsOtherNotesWhenCombiningErrors() {
        val result = build(
            load("fxc"), missing("fxc"),
            "E99996\tnote\t\t0\t0\t0\t0\tadditional compiler detail",
        )
        assertEquals("additional compiler detail", result.diagnostics.single().notes.single().message)
    }

    @Test
    fun combinesLibraryProbesWithTheCorrespondingCompilerError() {
        val ptx = build(load("nvrtc"), library("nvrtc"), missing("nvrtc"))
        assertEquals("[E00100] ${message("build.engine.missing.nvrtc")}", ptx.log)
        val metal = build(load("metal"), missing("metal"))
        assertEquals(message("build.engine.missing.metal"), metal.diagnostics.single().message)
        val tint = build(load("tint"), library("slang-tint"), missing("tint"))
        assertEquals(message("build.engine.missing.tint"), tint.diagnostics.single().message)
        val assembly = build(
            load("spirv-opt"), library("pthread"), library("slang-glslang-2026.24.2"),
            load("spirv-dis"), library("pthread"), library("slang-glslang-2026.24.2"), missing("spirv-dis"),
        )
        assertEquals("[E00100] ${message("build.engine.missing.glslang", "spirv-opt, spirv-dis")}", assembly.log)
    }

    @Test
    fun pathProbeAndSourceTextDoNotDiagnoseMissingTools() {
        val result = build(
            "dxc path: not found",
            "E15900\terror\tmain.slang\t1\t2\t1\t7\t#error: failed to load downstream compiler 'dxc'",
        )
        assertFalse(result.unavailable)
        assertEquals("main.slang", result.diagnostics.single().file?.name)
        assertTrue(result.log.endsWith("[E15900] #error: failed to load downstream compiler 'dxc'"))
    }

    @Test
    fun retainsUnrecognizedFailuresAndOtherCompilerOutput() {
        val result = build("compiler details", load("other"), library("other"), missing("other"))
        assertEquals(2, result.diagnostics.size)
        assertEquals("E99996", result.diagnostics.first().notes.single().code)
        assertTrue(result.log.startsWith("compiler details"))
        assertTrue(result.log.endsWith("could not find a suitable pass-through compiler for 'other'."))
    }
}
