package slanglsp.gpu.validation

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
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
)

/** Entries identify existing compiler reports only. A project file can never schedule a command or load a path. */
internal fun pipelineLinks(text: String): List<PipelineLink> {
    if (text.length > 65536) return emptyList()
    val root = try {
        JsonParser.parseString(text)
    } catch (_: JsonParseException) {
        return emptyList()
    }
    if (!root.isJsonArray || root.asJsonArray.size() > 256) return emptyList()
    val names = hashSetOf<String>()
    val links = mutableListOf<PipelineLink>()
    for (element in root.asJsonArray) {
        if (!element.isJsonObject) return emptyList()
        val row = element.asJsonObject
        val name = row["name"].string() ?: return emptyList()
        if (!names.add(name)) return emptyList()
        val buffer = row.has("writer") || row.has("reader")
        val first = row[if (buffer) "writer" else "vertex"].endpoint() ?: return emptyList()
        val second = row[if (buffer) "reader" else "fragment"].endpoint() ?: return emptyList()
        val shared = row["sharedRegisters"]
        if (shared != null && (buffer || !shared.isJsonPrimitive || !shared.asJsonPrimitive.isBoolean)) return emptyList()
        val keys = if (shared == null) 3 else 4
        if (row.size() != keys || first.size() != (if (buffer) 3 else 2) || first.size() != second.size()) return emptyList()
        val producer = first.entry() ?: return emptyList()
        val consumer = second.entry() ?: return emptyList()
        val written = if (buffer) first["buffer"].identifier() ?: return emptyList() else null
        val read = if (buffer) second["buffer"].identifier() ?: return emptyList() else null
        links.add(PipelineLink(name, producer, consumer, written, read, shared?.asBoolean == true))
    }
    return links
}

private fun JsonElement?.endpoint() = this?.takeIf { it.isJsonObject }?.asJsonObject

private fun JsonElement?.string() = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
    ?.asString?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }

private fun JsonElement?.identifier() = string()?.takeIf { it.isAsciiIdentifier() }

private fun JsonObject.entry(): PipelineEntry? {
    val path = get("file").string() ?: return null
    if ('\\' in path || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return PipelineEntry(path, get("entry").identifier() ?: return null)
}
