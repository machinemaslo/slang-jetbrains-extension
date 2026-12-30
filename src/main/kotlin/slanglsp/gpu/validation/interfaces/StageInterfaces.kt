package slanglsp.gpu.validation.interfaces

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.entryName
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.Signature

internal class StageConflict(
    val event: Long,
    val vertex: String,
    val input: Signature,
    val output: Signature?,
)

// The capture schema omits Component decorations and usage masks. A packed location is ambiguous,
// and a wide or unknown type could also occupy a subsequent location.
internal fun List<Signature>.locations(): Map<Long, Signature?> {
    val result = linkedMapOf<Long, Signature?>()
    for ((index, field) in withIndex()) {
        if (index % 1024 == 0) ProgressManager.checkCanceled()
        if (field.system.isBlank()) return emptyMap()
        if (field.system != "Undefined") continue
        if (field.slot !in 0L..Int.MAX_VALUE.toLong() || field.components !in 1..4 ||
            field.type != "Float" && field.type != "SInt" && field.type != "UInt"
        ) return emptyMap()
        result[field.slot] = if (field.slot in result) null else field
    }
    return result
}

// A larger producer vector can be legal with maintenance4.
internal fun Map<Long, Signature?>.firstConflict(outputs: Map<Long, Signature?>): Signature? {
    for ((slot, input) in this) {
        if (input == null) continue
        val output = outputs[slot]
        if (output == null && slot in outputs) continue
        if (output == null || input.type != output.type || input.components > output.components) return input
    }
    return null
}

/** Index signatures once per module and retain only the first witness per recorded draw pair. */
internal class StageInterfaces {
    private val conflicts = hashMapOf<String, MutableList<StageConflict>>()
    private val consumers = hashMapOf<String, MutableList<String>>()

    fun conflicts(fragment: String): List<StageConflict> = conflicts[fragment].orEmpty()

    fun consumers(vertex: String): List<String> = consumers[vertex].orEmpty()

    inner class Builder(private val frame: FrameAnalysis) {
        private val seen = hashSetOf<Pair<String, String>>()
        private val locations = hashMapOf<String, Map<Long, Signature?>>()

        fun record(event: FrameEvent) {
            if (event.shaders.size != 2 || "Drawcall" !in event.flags) return
            val vertex = event.shaders.singleOrNull { frame.shaders[it]?.stage == "Vertex" } ?: return
            val fragment = event.shaders.singleOrNull { frame.shaders[it]?.stage == "Pixel" } ?: return
            if (!seen.add(vertex to fragment)) return
            val vs = frame.shaders.getValue(vertex)
            val fs = frame.shaders.getValue(fragment)
            if (vs.encoding != "SPIRV" || fs.encoding != "SPIRV") return
            val outputs = locations.getOrPut(vertex) { vs.outputs.locations() }
            if (outputs.isEmpty()) return
            val inputs = locations.getOrPut(fragment) { fs.inputs.locations() }
            val input = inputs.firstConflict(outputs) ?: return
            val conflict = StageConflict(event.id, vertex, input, outputs[input.slot])
            conflicts.getOrPut(fragment) { arrayListOf() }.add(conflict)
            consumers.getOrPut(vertex) { arrayListOf() }.add(fragment)
        }
    }
}

// RuntimeFragment.entries contains only verified, current, uniquely located source entries.
internal fun RuntimeSnapshot.stageConflicts(
    path: String,
    contents: CharSequence,
    report: (Int, String, String, String, StageConflict) -> Unit,
) {
    if (path !in files) return
    for ((capture, fragment) in fragments) {
        val row = fragment.files[path] ?: continue
        val interfaces = fragment.versions.history.observations.stageInterfaces
        var checked = false
        for (id in row.contributors) {
            ProgressManager.checkCanceled()
            val entry = fragment.entries[id]?.takeIf { it.path == path } ?: continue
            val conflict = interfaces.conflicts(id).firstOrNull { it.vertex in fragment.entries } ?: continue
            if (!checked && fragment.reviewSources[path]?.contentEquals(contents) != true) break
            checked = true
            val modules = fragment.frame.shaders
            report(entry.offset, capture, modules.getValue(conflict.vertex).entryName, modules.getValue(id).entryName, conflict)
        }
    }
}
