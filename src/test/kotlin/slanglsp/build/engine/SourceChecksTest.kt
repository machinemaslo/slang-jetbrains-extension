package slanglsp.build.engine

import com.intellij.testFramework.LightVirtualFile
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.targets.ShaderOutput

internal class SourceChecksTest {
    @TempDir
    lateinit var scratch: Path

    private val target = ShaderTarget(LightVirtualFile("shader.slang"), "dispatchMain", "compute", 0)

    private fun recipe(
        output: ShaderOutput,
        source: String,
        stage: String = target.stage,
        profile: String = "",
        entry: String = target.entry,
    ): CheckCommand? {
        val binary = Files.writeString(scratch.resolve("shader.${output.suffix}"), source)
        val variant = ShaderVariant(target = output.id, profile = profile, includePaths = listOf("ignored"))
        return sourceCheck(output, binary, target.copy(stage = stage, entry = entry), variant)
    }

    @Test
    fun `only emitted source has a fixed tool`() {
        assertEquals(
            mapOf(
                ShaderOutput.GLSL to "glslangValidator", ShaderOutput.HLSL to "dxc",
                ShaderOutput.CPP to "clang++", ShaderOutput.CUDA to "nvcc",
                ShaderOutput.HPP to "clang++", ShaderOutput.CUH to "nvcc",
                ShaderOutput.METAL to "xcrun", ShaderOutput.WGSL to "naga",
            ),
            ShaderOutput.entries.associateWith(::sourceTool).filterValues { it != null },
        )
    }

    @Test
    fun `Vulkan uses main and DXC preserves the entry and model`() = runBlocking(Dispatchers.IO) {
        val glsl = checkNotNull(recipe(ShaderOutput.GLSL, "#version 450\n#line 1 0\nvoid main() {}", "fragment"))
        assertEquals(
            listOf("-V", "--target-env", "vulkan1.2", "-S", "frag", "-o", "checked.spv", "shader.glsl"),
            glsl.arguments,
        )
        assertEquals(scratch.resolve("checked.spv"), glsl.product)
        assertTrue(glsl.rejection.containsMatchIn("ERROR: 0:1: 'bad' : undeclared identifier"))
        assertFalse(glsl.rejection.containsMatchIn("ERROR: unable to open input file"))

        val hlsl = """
            #pragma pack_matrix(column_major)
            #ifdef SLANG_HLSL_ENABLE_NVAPI
            #include "nvHLSLExtns.h"
            #endif
            #ifndef __DXC_VERSION_MAJOR
            #pragma warning(disable : 3557)
            #endif
            #line 1 "shader.slang"
            void dispatchMain() {}
        """.trimIndent().replace("\n", "\r\n")
        val dxc = checkNotNull(recipe(ShaderOutput.HLSL, hlsl))
        assertEquals(listOf("-T", "cs_6_6", "-E", target.entry, "-Fo", "checked.dxil", "shader.hlsl"), dxc.arguments)
        assertEquals(scratch.resolve("checked.dxil"), dxc.product)
        assertTrue(dxc.rejection.containsMatchIn("shader.slang:1:5: error: use of undeclared identifier"))
        assertFalse(dxc.rejection.containsMatchIn("dxc failed : error: invalid profile"))
        assertEquals("ps_6_2", checkNotNull(recipe(ShaderOutput.HLSL, hlsl, "fragment", "sm_6_2")).arguments[1])
        val native = "$hlsl\nfloat16_t x;"
        assertTrue("-enable-16bit-types" in checkNotNull(recipe(ShaderOutput.HLSL, native, "fragment", "sm_6_2")).arguments)
        assertNull(recipe(ShaderOutput.HLSL, native, "fragment", "sm_6_1"))
        assertNull(recipe(ShaderOutput.HLSL, hlsl, "mesh", "sm_6_0"))
        assertNull(recipe(ShaderOutput.HLSL, hlsl, entry = "@file"))
        assertNull(recipe(ShaderOutput.HLSL, hlsl, profile = "sm_6_6 -Iproject"))
        assertNull(recipe(ShaderOutput.GLSL, "void main() {}", "unknown"))
    }

    @Test
    fun `native outputs stop before linking and WGSL only validates`() = runBlocking(Dispatchers.IO) {
        val cpp = checkNotNull(recipe(ShaderOutput.CPP, "void dispatchMain() {}"))
        assertEquals(listOf("--no-default-config", "-std=c++17", "-fsyntax-only", "shader.cpp"), cpp.arguments)
        val cuda = checkNotNull(recipe(ShaderOutput.CUDA, "extern \"C\" __global__ void dispatchMain() {}"))
        assertEquals(listOf("--std=c++17", "--ptx", "-o", "checked.ptx", "shader.cu"), cuda.arguments)
        assertEquals(scratch.resolve("checked.ptx"), cuda.product)
        assertTrue(cuda.rejection.containsMatchIn("shader.cu(3): error #20: identifier is undefined"))
        assertFalse(cuda.rejection.containsMatchIn("nvcc fatal : Cannot find compiler"))

        val headers = "#include <metal_stdlib>\n#include <metal_math>\n#include <metal_texture>\n"
        val metal = checkNotNull(recipe(ShaderOutput.METAL, headers + "using namespace metal;"))
        assertEquals(listOf("-sdk", "macosx", "metal", "-fsyntax-only", "shader.metal"), metal.arguments)
        assertFalse(metal.rejection.containsMatchIn("xcrun: error: unable to find utility"))
        val wgsl = checkNotNull(recipe(ShaderOutput.WGSL, "@compute @workgroup_size(1) fn main() {}"))
        assertEquals(listOf("shader.wgsl"), wgsl.arguments)
        assertTrue(wgsl.rejection.containsMatchIn("error: expected identifier\n  ┌─ shader.wgsl:1:3"))
        assertFalse(wgsl.rejection.containsMatchIn("error: unexpected argument"))
    }

    @Test
    fun `native preludes must belong to the selected external installation`() = runBlocking(Dispatchers.IO) {
        val project = Files.createDirectory(scratch.resolve("project"))
        val bin = Files.createDirectories(scratch.resolve("sdk/bin"))
        val compiler = Files.createFile(bin.resolve("slangc"))
        val include = Files.createDirectory(scratch.resolve("sdk/include"))
        val header = Files.createFile(include.resolve("slang-cpp-prelude.h")).toRealPath()
        assertEquals(header, compilerPrelude(compiler, ShaderOutput.CPP, project))
        assertEquals(header, compilerPrelude(compiler, ShaderOutput.HPP, project))
        assertNull(compilerPrelude(compiler, ShaderOutput.HPP, scratch))
        assertNull(compilerPrelude(compiler, ShaderOutput.CPP, scratch))
        assertNull(compilerPrelude(compiler, ShaderOutput.CUDA, project))
        val variant = ShaderVariant(target = "cpp", profile = "")
        val output = project.resolve("shader.cpp")
        fun check(path: Path): CheckCommand? {
            Files.writeString(output, "#include \"$path\"\nvoid dispatchMain() {}\n")
            return sourceCheck(ShaderOutput.CPP, output, target, variant, header)
        }
        assertTrue(check(header) != null)
        assertNull(check(project.resolve(header.fileName)))
    }

    @Test
    fun `foreign headers and alternate directive spellings disable checking`() = runBlocking(Dispatchers.IO) {
        val unsafe = listOf(
            "#include \"${scratch.resolve("slang-cpp-prelude.h")}\"",
            "#include <other>", "# include HEADER", "/* comment */ #import \"header\"",
            "#inc\\\nlude \"header\"", "%:include \"header\"", "??=include \"header\"",
            "#pragma clang module import Other", "_Pragma(\"other\")", "asm(\".incbin file\");",
            "#line 1 \"source\"\n#define READ(file) file",
        )
        for (line in unsafe) {
            assertNull(recipe(ShaderOutput.CPP, line), line)
            assertNull(recipe(ShaderOutput.HPP, "#pragma once\n\n$line"), line)
            assertNull(recipe(ShaderOutput.CUH, "#pragma once\n\n$line"), line)
        }
        assertNull(recipe(ShaderOutput.HLSL, "#include \"nvHLSLExtns.h\""))
        assertNull(recipe(ShaderOutput.CUDA, "#include \"slang-cuda-prelude.h\""))
        assertNull(recipe(ShaderOutput.METAL, "#include <metal_stdlib>\n#include <other>"))
        assertNull(recipe(ShaderOutput.GLSL, "#version 450\n#include \"other\""))

        val malformed = Files.write(scratch.resolve("shader.cpp"), byteArrayOf(-1))
        assertNull(sourceCheck(ShaderOutput.CPP, malformed, target, ShaderVariant(target = "cpp", profile = "")))
    }
}
