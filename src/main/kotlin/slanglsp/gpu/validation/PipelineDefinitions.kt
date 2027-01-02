package slanglsp.gpu.validation

import slanglsp.build.ShaderTarget

/** Session-local selection. An edit may move the entry, but cannot change its file, name or stage. */
internal class StageSelection(val vertex: ShaderTarget? = null, val fragment: ShaderTarget? = null) {
    fun contains(target: ShaderTarget): Boolean {
        val selected = if (target.stage == "vertex") vertex else fragment
        return selected?.copy(offset = target.offset) == target
    }

    fun toggle(target: ShaderTarget): StageSelection {
        val next = target.takeUnless(::contains)
        return when (target.stage) {
            "vertex" -> StageSelection(next, fragment)
            "fragment" -> StageSelection(vertex, next)
            else -> this
        }
    }
}

internal data class PipelineEntry(val path: String, val entry: String)

internal class PipelineLink(
    val name: String,
    val producer: PipelineEntry,
    val consumer: PipelineEntry,
    val sharedRegisters: Boolean = false,
)
