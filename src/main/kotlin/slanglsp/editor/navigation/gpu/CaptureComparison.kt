package slanglsp.editor.navigation.gpu

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import slanglsp.gpu.runtime.entryName
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent

private data class Stage(val stage: String, val entry: String, val path: String)

private fun FrameAnalysis.stages(event: FrameEvent): List<Stage>? {
    if (event.shaders.isEmpty()) return null
    return event.shaders.map {
        val shader = shaders[it] ?: return null
        val source = shader.sources.getOrNull(shader.sourceIndex) ?: shader.sources.singleOrNull() ?: return null
        if (source.path.isBlank() || shader.entryName.isBlank() || shader.stage.isBlank()) return null
        Stage(shader.stage, shader.entryName, source.path)
    }.sortedBy { it.stage }
}

/** Never infer continuity from event numbers, occurrence order or RenderDoc resource IDs. */
internal suspend fun matchingDraw(current: FrameAnalysis, event: FrameEvent, previous: FrameAnalysis): FrameEvent? {
    val stages = current.stages(event) ?: return null
    val context = currentCoroutineContext()
    fun unique(frame: FrameAnalysis): FrameEvent? {
        var result: FrameEvent? = null
        for (candidate in frame.events) {
            context.ensureActive()
            if (candidate.marker != event.marker || candidate.shaders.size != stages.size || frame.stages(candidate) != stages) continue
            if (result != null) return null
            result = candidate
        }
        return result
    }
    return if (unique(current) === event) unique(previous) else null
}
