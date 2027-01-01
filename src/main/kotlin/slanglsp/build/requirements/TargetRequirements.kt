package slanglsp.build.requirements

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.build.targets.shaderOutput

internal const val TARGET_REQUIREMENTS_FILE = "slang-targets.json"
internal const val MAX_REQUIREMENTS_BYTES = 65536
private const val HEADER_BYTES = 65536

internal data class RequirementDiagnostic(val target: String, val field: String, val value: String) {
    val message: String get() = message("build.requirements.unsupported", target, this.field, value)
}

internal class TargetRequirements(
    private val targets: Map<String, Map<String, Set<String>>>,
) {
    /** Call on an IO thread with the output of a successful compiler invocation. */
    fun check(path: Path, target: String): List<RequirementDiagnostic> {
        val id = shaderOutput(target)?.id ?: return emptyList()
        val rules = targets[id] ?: return emptyList()
        val header = try {
            Files.newInputStream(path).use { it.readNBytes(HEADER_BYTES + 1) }
        } catch (_: IOException) {
            return emptyList()
        }
        val declarations = if (id == "spirv") {
            binaryDeclarations(header)
        } else {
            // A partial line at the read boundary is never evidence.
            val end = if (header.size <= HEADER_BYTES) header.size else header.lastIndexOf('\n'.code.toByte())
            if (end <= 0) return emptyList()
            textDeclarations(id, String(header, 0, end, Charsets.UTF_8).removePrefix("\uFEFF"))
        }
        return declarations.orEmpty().mapNotNull { (field, value) ->
            val allowed = rules[field] ?: return@mapNotNull null
            if (value in allowed) null else RequirementDiagnostic(id, field, value)
        }
    }
}

internal val identifier = Regex("[A-Za-z_][A-Za-z_0-9]{0,127}")
internal val architecture = Regex("sm_[0-9]{2,3}[af]?")
internal val triple = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
internal val extensionName = Regex("SPV_[A-Za-z0-9_]{1,124}")
private val capabilityId = Regex("0|[1-9][0-9]{0,8}")
private val formats = mapOf(
    "wgsl" to mapOf("enable" to identifier, "requires" to identifier),
    "ptx" to mapOf(".target" to architecture),
    "llvm-shader-ir" to mapOf("target triple" to triple),
    "spirv" to mapOf("OpCapability" to capabilityId, "OpExtension" to extensionName),
    "spirv-asm" to mapOf("OpCapability" to identifier, "OpExtension" to extensionName),
)

/** Parse atomically: a typo or duplicate anywhere invalidates the entire file. */
internal fun parseTargetRequirements(text: String): TargetRequirements? {
    if (text.length > MAX_REQUIREMENTS_BYTES || text.toByteArray().size > MAX_REQUIREMENTS_BYTES) return null
    return try {
        JsonReader(text.reader()).use { reader ->
            reader.strictness = Strictness.STRICT
            val targets = reader.uniqueObject { target ->
                val fields = formats[target] ?: return@uniqueObject null
                reader.uniqueObject { field -> fields[field]?.let(reader::allowlist) }
            } ?: return null
            if (reader.peek() == JsonToken.END_DOCUMENT) TargetRequirements(targets) else null
        }
    } catch (_: IOException) {
        null
    }
}

private fun <T : Any> JsonReader.uniqueObject(read: (String) -> T?): Map<String, T>? {
    if (peek() != JsonToken.BEGIN_OBJECT) return null
    beginObject()
    val entries = mutableMapOf<String, T>()
    while (peek() == JsonToken.NAME) {
        val name = nextName()
        if (name in entries) return null
        entries[name] = read(name) ?: return null
    }
    if (entries.isEmpty() || peek() != JsonToken.END_OBJECT) return null
    endObject()
    return entries
}

private fun JsonReader.allowlist(pattern: Regex): Set<String>? {
    if (peek() != JsonToken.BEGIN_ARRAY) return null
    beginArray()
    val values = mutableSetOf<String>()
    while (peek() == JsonToken.STRING) {
        val value = nextString()
        if (values.size >= 256 || !pattern.matches(value) || !values.add(value)) return null
    }
    if (peek() != JsonToken.END_ARRAY) return null
    endArray()
    return values
}
