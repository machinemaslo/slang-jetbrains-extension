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
internal class Locations(private val fields: Map<Long, Signature?>, private val uncertainFrom: Long) {
    operator fun get(slot: Long) = fields[slot]

    fun isEmpty() = fields.isEmpty()

    // A larger producer vector can be legal with maintenance4.
    fun firstConflict(outputs: Locations): Signature? {
        for ((slot, input) in fields) {
            ProgressManager.checkCanceled()
            if (input == null) continue
            val output = outputs[slot]
            if (output == null && (slot in outputs.fields || slot >= outputs.uncertainFrom)) continue
            if (output == null || input.type != output.type || input.components > output.components) return input
        }
        return null
    }
}

internal fun List<Signature>.locations(reserved: Set<Long> = emptySet()): Locations {
    val result = linkedMapOf<Long, Signature?>()
    for (slot in reserved) result[slot] = null
    var uncertainFrom = Long.MAX_VALUE
    for ((index, field) in withIndex()) {
        if (index % 1024 == 0) ProgressManager.checkCanceled()
        if (field.system.isNotBlank() && field.system != "Undefined") continue
        if (field.slot !in 0L..Int.MAX_VALUE.toLong()) {
            uncertainFrom = 0
            continue
        }
        val known = field.system == "Undefined" && field.components in 1..4 && when (field.type) {
            "Float", "Half", "SInt", "UInt", "SShort", "UShort" -> true
            else -> false
        }
        if (!known) uncertainFrom = minOf(uncertainFrom, field.slot)
        result[field.slot] = field.takeIf { known && field.slot !in result }
    }
    return Locations(result, uncertainFrom)
}

/** Index signatures once per module and retain only the first witness per recorded draw pair. */
internal class StageInterfaces {
    private val conflicts = hashMapOf<String, MutableList<StageConflict>>()
    private val consumers = hashMapOf<String, MutableList<String>>()

    fun conflicts(fragment: String): List<StageConflict> = conflicts[fragment].orEmpty()

    fun consumers(vertex: String): List<String> = consumers[vertex].orEmpty()

    inner class Builder(private val frame: FrameAnalysis) {
        private val seen = hashSetOf<Pair<String, String>>()
        private val locations = hashMapOf<String, Locations>()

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
