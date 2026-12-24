package slanglsp.gpu.connections

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.TraceFact

/** Ordered, per-capture resource versions. Reject the entire trace on malformed or incomplete rows. */
internal fun traceFacts(text: CharSequence): List<TraceFact> {
    val lines = text.lineSequence().iterator()
    if (!lines.hasNext() || lines.next() != "slang-gpu-v1") return emptyList()
    val facts = mutableListOf<TraceFact>()
    for (line in lines) {
        ProgressManager.checkCanceled()
        if (line.isEmpty()) continue
        val columns = line.split('\t', limit = 8)
        if (columns.size != 7 || columns.any { it.isBlank() || it.length > 1024 }) return emptyList()
        val (op, resource, path, entry, hash) = columns
        val store = when (op) {
            "store" -> true
            "sample" -> false
            else -> return emptyList()
        }
        val set = columns[5].toIntOrNull() ?: return emptyList()
        val slot = columns[6].toIntOrNull() ?: return emptyList()
        val validSet = if (store) set == -1 else set >= 0
        if (slot < 0 || !validSet || hash.length != 64 || hash.any { it !in "0123456789abcdef" }) return emptyList()
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." } || '\\' in path) return emptyList()
        val address = if (store) Address.Color(slot, 0) else Address.Vulkan(set, slot, 0)
        facts.add(TraceFact(resource, path, entry, hash, address))
    }
    return facts
}
