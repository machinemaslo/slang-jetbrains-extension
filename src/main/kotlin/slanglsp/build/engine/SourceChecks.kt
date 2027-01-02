package slanglsp.build.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.language.isAsciiIdentifier

internal fun sourceTool(output: ShaderOutput): String? = when (output) {
    ShaderOutput.GLSL -> "glslangValidator"
    ShaderOutput.HLSL -> "dxc"
    ShaderOutput.CPP, ShaderOutput.HPP -> "clang++"
    ShaderOutput.CUDA, ShaderOutput.CUH -> "nvcc"
    ShaderOutput.METAL -> "xcrun"
    ShaderOutput.WGSL -> "naga"
    else -> null
}

private val glslStages = mapOf(
    "compute" to "comp", "vertex" to "vert", "fragment" to "frag", "geometry" to "geom",
    "hull" to "tesc", "domain" to "tese", "mesh" to "mesh", "amplification" to "task",
    "raygeneration" to "rgen", "intersection" to "rint", "anyhit" to "rahit",
    "closesthit" to "rchit", "miss" to "rmiss", "callable" to "rcall",
)
private val hlslStages = mapOf(
    "compute" to "cs", "vertex" to "vs", "fragment" to "ps", "geometry" to "gs",
    "hull" to "hs", "domain" to "ds", "mesh" to "ms", "amplification" to "as",
)

// Require source locations so an unavailable SDK, unsupported option or driver failure is inconclusive.
private val clangError = Regex("""(?m)^.+:\d+:\d+: error: \S""")
private val glslError = Regex("""(?m)^ERROR: .+:\d+: \S""")
private val cudaError = Regex("""(?m)^.+\(\d+\): error(?: #\d+)?: \S""")
private val nagaError = Regex("""(?m)^error: .+\r?\n\s*[┌╭]─+ .*\.wgsl:\d+:\d+""")
private val sourceName = Regex("""[A-Za-z0-9_][A-Za-z0-9_.-]*""")
private val nativePrecision = Regex("""\b(?:half|(?:float|u?int)16_t)(?:[1-4](?:x[1-4])?)?\b""")

/** The runner uses the private scratch directory as cwd. Keep even nested compiler argv free of host paths. */
internal fun sourceCheck(
    output: ShaderOutput,
    binary: Path,
    target: ShaderTarget,
    variant: ShaderVariant,
    prelude: Path? = null,
    onSource: (String) -> Unit = {},
): CheckCommand? {
    val input = binary.fileName.toString()
    if (!sourceName.matches(input) || !input.endsWith(".${output.suffix}") || variant.profile !in output.profiles) return null
    if (sourceTool(output) == null) return null
    val source = try {
        if (!Files.isRegularFile(binary, NOFOLLOW_LINKS) || Files.size(binary) !in 1L..MAX_SOURCE_BYTES.toLong()) return null
        Files.readString(binary).replace("\r\n", "\n").takeIf { safeSource(it, output, prelude) } ?: return null
    } catch (_: IOException) {
        // A missing prelude or undecodable source cannot be checked independently.
        return null
    }
    if (output == ShaderOutput.WGSL || output == ShaderOutput.HLSL || output == ShaderOutput.GLSL) onSource(source)
    return when (output) {
        ShaderOutput.GLSL -> {
            val stage = glslStages[target.stage] ?: return null
            CheckCommand(
                listOf("-V", "--target-env", "vulkan1.2", "-S", stage, "-o", "checked.spv", input),
                glslError, binary.resolveSibling("checked.spv"),
            )
        }
        ShaderOutput.HLSL -> {
            val stage = hlslStages[target.stage] ?: return null
            if (!target.entry.isAsciiIdentifier()) return null
            val model = variant.profile.ifEmpty { "sm_6_6" }.removePrefix("sm_")
            if ((stage == "ms" || stage == "as") && model < "6_5") return null
            val precision = nativePrecision.containsMatchIn(source)
            if (precision && model < "6_2") return null
            val args = buildList {
                addAll(listOf("-T", "${stage}_$model", "-E", target.entry))
                if (precision) add("-enable-16bit-types")
                addAll(listOf("-Fo", "checked.dxil", input))
            }
            CheckCommand(args, clangError, binary.resolveSibling("checked.dxil"))
        }
        ShaderOutput.HPP -> CheckCommand(listOf("--no-default-config", "-std=c++17", "-x", "c++", "-fsyntax-only", input), clangError)
        ShaderOutput.CUH -> CheckCommand(
            listOf("--std=c++17", "-x", "cu", "--ptx", "-o", "checked.ptx", input),
            cudaError, binary.resolveSibling("checked.ptx"),
        )
        ShaderOutput.CPP -> CheckCommand(listOf("--no-default-config", "-std=c++17", "-fsyntax-only", input), clangError)
        ShaderOutput.CUDA -> CheckCommand(
            listOf("--std=c++17", "--ptx", "-o", "checked.ptx", input),
            cudaError, binary.resolveSibling("checked.ptx"),
        )
        ShaderOutput.METAL -> CheckCommand(listOf("-sdk", "macosx", "metal", "-fsyntax-only", input), clangError)
        ShaderOutput.WGSL -> CheckCommand(listOf(input), nagaError)
        else -> null
    }
}

private const val MAX_SOURCE_BYTES = 8 * 1024 * 1024
private val lineMarker = Regex("""#line \d+(?: \d+| "[^"#\r\n]*")?""")
private val glslDirective = Regex("""#(?:version \d+|extension GL_\w+ *: *(?:enable|require))""")
private val unsafeTokens = Regex("""%:|\?\?|_Pragma|__pragma|\b(?:import|asm|__asm|__asm__)\b""")
private val metalHeaders = setOf("#include <metal_stdlib>", "#include <metal_math>", "#include <metal_texture>")
private val matrixPragmas = setOf("#pragma pack_matrix(column_major)", "#pragma pack_matrix(row_major)")
private const val NVAPI_GUARD = "#ifdef SLANG_HLSL_ENABLE_NVAPI\n#include \"nvHLSLExtns.h\"\n#endif\n"

// Only recognize Slang's fixed preambles. In particular the NVAPI include is safe only inside
// its disabled guard at the start of the translation unit, before any possible macro definition.
private fun safeSource(source: String, output: ShaderOutput, prelude: Path?): Boolean {
    if ('\u0000' in source || '\r' in source) return false
    if (output == ShaderOutput.WGSL) return true
    if (unsafeTokens.containsMatchIn(source)) return false
    if (output == ShaderOutput.HPP || output == ShaderOutput.CUH) {
        val prefix = "#pragma once\n\n"
        if (!source.startsWith(prefix)) return false
        val language = if (output == ShaderOutput.HPP) ShaderOutput.CPP else ShaderOutput.CUDA
        return safeSource(source.removePrefix(prefix), language, prelude)
    }
    val first = source.substringBefore('\n')
    val body = when (output) {
        ShaderOutput.HLSL -> {
            val preamble = if (first in matrixPragmas) source.substringAfter('\n') else source
            preamble.removePrefix(NVAPI_GUARD)
        }
        ShaderOutput.CPP, ShaderOutput.CUDA -> {
            val expected = prelude?.toString()?.replace(File.separatorChar, '/')
            if (expected != null && first.replace(File.separatorChar, '/') == "#include \"$expected\"") {
                source.substringAfter('\n')
            } else source
        }
        else -> source
    }
    return body.lineSequence().all { line ->
        when {
            '#' !in line -> '\\' !in line
            lineMarker.matches(line) -> true
            output == ShaderOutput.GLSL -> glslDirective.matches(line)
            output == ShaderOutput.METAL -> line in metalHeaders
            output == ShaderOutput.CPP -> line == "#ifdef SLANG_PRELUDE_NAMESPACE" || line == "#endif"
            output == ShaderOutput.CUDA -> line == "#define globalParams_0 (&SLANG_globalParams)"
            output == ShaderOutput.HLSL -> line == "#ifndef __DXC_VERSION_MAJOR" ||
                line == "#pragma warning(disable : 3557)" || line == "#endif"
            else -> false
        }
    }
}

// Resolve only from the selected compiler installation. Never probe paths supplied by generated source.
internal fun compilerPrelude(compiler: Path?, output: ShaderOutput, projectRoot: Path?): Path? {
    if (compiler == null) return null
    val header = when (output) {
        ShaderOutput.CPP, ShaderOutput.HPP -> "slang-cpp-prelude.h"
        ShaderOutput.CUDA, ShaderOutput.CUH -> "slang-cuda-prelude.h"
        else -> return null
    }
    return try {
        val bin = compiler.toRealPath().parent ?: return null
        val root = when {
            bin.endsWith("bin") -> bin.parent
            bin.endsWith(Path.of("tools", "shader-slang")) -> bin.parent.parent
            else -> null
        } ?: return null
        if (root.parent == null || projectRoot != null && root.startsWith(projectRoot.toRealPath())) return null
        val expected = root.resolve("include").resolve(header)
        expected.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.toRealPath() == it }
    } catch (_: IOException) {
        null
    }
}
