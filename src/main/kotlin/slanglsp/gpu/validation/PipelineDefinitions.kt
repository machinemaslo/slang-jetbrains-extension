package slanglsp.gpu.validation

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import slanglsp.language.isAsciiIdentifier

internal const val PIPELINE_FILE = "slang-pipelines.json"

internal fun pipelineFile(project: Project): VirtualFile? =
    project.basePath?.let { LocalFileSystem.getInstance().findFileByPath("$it/$PIPELINE_FILE") }

internal data class PipelineEntry(val path: String, val entry: String)

internal class PipelineLink(
    val name: String,
    val producer: PipelineEntry,
    val consumer: PipelineEntry,
    val written: String?,
    val read: String?,
    val sharedRegisters: Boolean = false,
    val host: HostLayout? = null,
)

internal class HostLayout(val stride: Int?, val offsets: Map<String, Int>)

private val fieldSegment = Regex("""[A-Za-z_][A-Za-z_0-9]*(?:\[(?:0|[1-9][0-9]?)]){0,2}""")

private fun JsonObject.hostLayout(): HostLayout? {
    if (size() == 0 || keySet().any { it != "stride" && it != "offsets" }) return null
    val stride = get("stride")?.let { it.bytes()?.takeIf { size -> size in 1..65536 } ?: return null }
    val offsets = linkedMapOf<String, Int>()
    if (has("offsets")) {
        val fields = get("offsets").objectOrNull() ?: return null
        if (fields.size() !in 1..128) return null
        for ((name, value) in fields.entrySet()) {
            if (name.length > 256 || name.split('.').any { !fieldSegment.matches(it) }) return null
            val offset = value.bytes() ?: return null
            if (offset !in 0 until (stride ?: 65536)) return null
            offsets[name] = offset
        }
    }
    return HostLayout(stride, offsets)
}

private fun JsonElement.bytes() = takeIf { isJsonPrimitive && asJsonPrimitive.isNumber }?.asInt

// Reject duplicate keys before Gson can silently replace a buffer name or a host offset.
private fun JsonReader.readObject(depth: Int): JsonObject? {
    if (depth > 3 || peek() != JsonToken.BEGIN_OBJECT) return null
    beginObject()
    val row = JsonObject()
    while (hasNext()) {
        val key = nextName()
        if (row.has(key)) return null
        when (peek()) {
            JsonToken.BEGIN_OBJECT -> row.add(key, readObject(depth + 1) ?: return null)
            JsonToken.STRING -> row.addProperty(key, nextString())
            JsonToken.NUMBER -> row.addProperty(key, nextString().toIntOrNull() ?: return null)
            JsonToken.BOOLEAN -> row.addProperty(key, nextBoolean())
            else -> return null
        }
    }
    endObject()
    return row
}

/** Entries identify existing compiler reports only. A project file can never schedule a command or load a path. */
internal fun pipelineLinks(text: String): List<PipelineLink> {
    if (text.length > 65536) return emptyList()
    return try {
        JsonReader(text.reader()).use { it.links() }
    } catch (_: IOException) {
        emptyList()
    }
}

private fun JsonReader.links(): List<PipelineLink> {
    if (peek() != JsonToken.BEGIN_ARRAY) return emptyList()
    beginArray()
    val names = hashSetOf<String>()
    val links = mutableListOf<PipelineLink>()
    while (hasNext()) {
        if (links.size >= 256) return emptyList()
        val row = readObject(1) ?: return emptyList()
        val name = row["name"].string() ?: return emptyList()
        if (!names.add(name)) return emptyList()
        val buffer = row.has("writer") || row.has("reader")
        val first = row[if (buffer) "writer" else "vertex"].objectOrNull() ?: return emptyList()
        val second = row[if (buffer) "reader" else "fragment"].objectOrNull() ?: return emptyList()
        val shared = row["sharedRegisters"]
        if (shared != null && (buffer || !shared.isJsonPrimitive || !shared.asJsonPrimitive.isBoolean)) return emptyList()
        val host = row["host"]?.let {
            if (!buffer) return emptyList()
            it.objectOrNull()?.hostLayout() ?: return emptyList()
        }
        val keys = if (shared == null && host == null) 3 else 4
        if (row.size() != keys || first.size() != (if (buffer) 3 else 2) || first.size() != second.size()) return emptyList()
        val producer = first.entry() ?: return emptyList()
        val consumer = second.entry() ?: return emptyList()
        val written = if (buffer) first["buffer"].identifier() ?: return emptyList() else null
        val read = if (buffer) second["buffer"].identifier() ?: return emptyList() else null
        links.add(PipelineLink(name, producer, consumer, written, read, shared?.asBoolean == true, host))
    }
    endArray()
    return if (peek() == JsonToken.END_DOCUMENT) links else emptyList()
}

private fun JsonElement?.objectOrNull() = this?.takeIf { it.isJsonObject }?.asJsonObject

private fun JsonElement?.string() = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
    ?.asString?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }

private fun JsonElement?.identifier() = string()?.takeIf { it.isAsciiIdentifier() }

private fun JsonObject.entry(): PipelineEntry? {
    val path = get("file").string() ?: return null
    if ('\\' in path || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return PipelineEntry(path, get("entry").identifier() ?: return null)
}
