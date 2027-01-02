package slanglsp.build.targets

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message

private const val HEADER_LIMIT = 4096
private val wgslDirective = Regex("""(?:requires|enable) [a-zA-Z_][a-zA-Z_0-9]{0,95};""")
private val ptxVersion = Regex("""\.version ([0-9]{1,2}\.[0-9]{1,2})""")
private val ptxTarget = Regex("""\.target (sm_[0-9]{2,3}[af]?)""")
private val llvmTriple = Regex("""target triple = "([a-zA-Z0-9_.-]{1,96})"""")
private val metalName = Regex("[a-zA-Z_][a-zA-Z_0-9]{0,255}")

/** Optional Build log details from a manual build. These are never pipeline or runtime evidence. */
internal fun artifactDetails(path: Path, target: String): String? = try {
    readDetails(path, target)
} catch (_: IOException) {
    // An optional summary must not prevent publication of the compiler output.
    null
}

private fun readDetails(path: Path, target: String): String? {
    val format = shaderOutput(target)
    if (format != ShaderOutput.SPIRV && format != ShaderOutput.SPIRV_ASM &&
        format != ShaderOutput.METALLIB && format != ShaderOutput.WGSL &&
        format != ShaderOutput.PTX && format != ShaderOutput.LLVM_SHADER_IR
    ) return null
    val header = Files.newInputStream(path).use { it.readNBytes(HEADER_LIMIT) }
    if (format == ShaderOutput.SPIRV) return spirvSummary(binaryDeclarations(header))
    if (format == ShaderOutput.METALLIB) {
        return metalFunction(header, Files.size(path))?.let { message("build.output.metal.function", it) }
    }

    // Ignore an incomplete last line, including tokens split at the read limit.
    val end = header.lastIndexOf('\n'.code.toByte())
    if (end < 0) return null
    val text = String(header, 0, end, Charsets.US_ASCII)
    if (format == ShaderOutput.SPIRV_ASM) return spirvSummary(assemblyDeclarations(text))
    val lines = text.lineSequence().map { it.trim() }
    return when (format) {
        ShaderOutput.WGSL -> {
            val directives = lines.takeWhile(wgslDirective::matches).take(9).toList()
            if (directives.size !in 1..8) return null
            message("build.output.wgsl.directives", directives.joinToString(" "))
        }
        ShaderOutput.PTX -> {
            val statements = lines.filterNot { it.isEmpty() || it.startsWith("//") }.iterator()
            if (!statements.hasNext()) return null
            val version = ptxVersion.matchEntire(statements.next())?.groupValues?.get(1) ?: return null
            if (!statements.hasNext()) return null
            val architecture = ptxTarget.matchEntire(statements.next())?.groupValues?.get(1) ?: return null
            message("build.output.ptx.target", version, architecture)
        }
        ShaderOutput.LLVM_SHADER_IR -> {
            val triple = lines.take(8).mapNotNull { llvmTriple.matchEntire(it) }.singleOrNull() ?: return null
            message("build.output.llvm.triple", triple.groupValues[1])
        }
    }
}

private fun spirvSummary(declarations: Set<Pair<String, String>>?): String? {
    if (declarations.isNullOrEmpty()) return null
    val summary = declarations.take(16).joinToString(", ") { (kind, value) -> "$kind $value" }
    return message("build.output.spirv.requirements", if (declarations.size > 16) "$summary…" else summary)
}

/** Recognize only the single-function macOS MTLB table observed in the pinned native fixture. */
internal fun metalFunction(header: ByteArray, size: Long): String? {
    if (header.size < 104) return null
    val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    if (data.getInt(0) != 0x424c544d || data.getLong(16) != size || data.getLong(24) != 88L) return null
    val length = data.getInt(92)
    if (data.getInt(88) != 1 || length !in 16..header.size - 92 || data.getLong(32) != length.toLong()) return null
    if (data.getInt(96) != 0x454d414e || data.getInt(92 + length - 4) != 0x54444e45) return null
    val count = data.getShort(100).toInt()
    if (count !in 2..257 || 102 + count > 92 + length - 4 || header[101 + count] != 0.toByte()) return null
    return String(header, 102, count - 1, Charsets.US_ASCII).takeIf(metalName::matches)
}
