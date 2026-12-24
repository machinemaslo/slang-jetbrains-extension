package slanglsp.editor.rendergraph

import com.intellij.diff.DiffManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.entryName
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId

internal data class SourceJump(val path: String, val offset: Int, val label: String) {
    override fun toString() = label
}

internal fun RuntimeFragment.entryJump(key: String): SourceJump? {
    val (path, offset) = entries[key] ?: return null
    val shader = frame.shaders.getValue(key)
    return SourceJump(path, offset, "${stageName(shader.stage)}  ·  ${shader.entryName}  ·  $path")
}

internal fun RuntimeFragment.eventJump(event: Long) =
    byEvent[event]?.shaders?.asReversed()?.firstNotNullOfOrNull(::entryJump)

/** All jumps and comparisons must still refer to the current capture revision. */
internal class InspectorNavigation(
    private val project: Project,
    private val capture: String,
    private val fragment: RuntimeFragment,
) {
    var onReveal: (NodeId, FrameEdge?) -> Unit = { _, _ -> }

    fun reveal(id: NodeId) = onReveal(id, null)

    fun reveal(link: FrameEdge) = onReveal(link.version, link)

    private fun current() = !project.isDisposed && project.service<RuntimeIndex>().snapshot.fragments[capture] === fragment

    fun compare(shader: ShaderReviewModel.Source) {
        if (current()) DiffManager.getInstance().showDiff(project, shader.comparison(project))
    }

    fun compare(inspection: Inspection) {
        if (!current()) return
        val request = inspection.request.copy(large = true)
        TextureFile(capture, fragment.digest, inspection, request, compare = true).open(project)
    }

    fun descriptor(jump: SourceJump): OpenFileDescriptor? {
        if (!current()) return null
        val file = fragment.files[jump.path]?.file?.takeIf { it.isValid } ?: return null
        return OpenFileDescriptor(project, file, jump.offset)
    }

    fun open(jump: SourceJump) {
        descriptor(jump)?.navigate(true)
    }

    fun eventSource(event: Long): (() -> Unit)? = fragment.eventJump(event)?.let { jump -> { open(jump) } }

    fun sourceLink(text: String, jump: SourceJump) = inspectorLink(text, jump.path) { open(jump) }
}
