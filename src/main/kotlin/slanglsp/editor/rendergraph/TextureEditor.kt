package slanglsp.editor.rendergraph

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBLabel
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.io.IOException
import javax.swing.JPanel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeIndex
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.Preview
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.TexturePreviews

internal class TextureFile(
    val capture: String,
    val digest: String,
    val selection: Inspection,
    val request: ImageRequest,
    val compare: Boolean = false,
) : LightVirtualFile(
    "${selection.resource.name.ifBlank { request.resource }} · " +
        if (compare) message("graph.compare", request.event.toString()) else "#${request.event}",
    PlainTextFileType.INSTANCE, "",
) {
    init {
        isWritable = false
    }

    fun open(project: Project) {
        val manager = FileEditorManager.getInstance(project)
        val existing = manager.openFiles.filterIsInstance<TextureFile>().firstOrNull {
            it.capture == capture && it.digest == digest && it.selection == selection && it.request == request &&
                it.compare == compare
        }
        manager.openFile(existing ?: this, true, true)
    }
}

/** A pinned event and subresource, independent of the graph editor's current selection. */
internal class TextureEditor(project: Project, private val texture: TextureFile) : UserDataHolderBase(), FileEditor {
    private val host = JPanel(BorderLayout())
    private val job = project.service<GraphEditors>().observe {
        val source = project.service<TexturePreviews>()
        val index = project.service<RuntimeIndex>()
        index.snapshots.map { it.fragments[texture.capture]?.takeIf { data -> data.digest == texture.digest } }
            .distinctUntilChanged().collectLatest { fragment ->
                host.removeAll()
                if (fragment == null) {
                    host.add(JBLabel(message("graph.unavailable")))
                    host.revalidate()
                    host.repaint()
                    return@collectLatest
                }
                coroutineScope {
                    val session = InspectionSession(this, source, texture.capture, texture.digest)
                    val panel = ImagePanel()
                    val changes = MutableStateFlow(0)
                    panel.picture.session = session
                    panel.picture.locate = { event ->
                        val manager = FileEditorManager.getInstance(project)
                        val file = manager.openFiles.filterIsInstance<GraphFile>().firstOrNull { it.capture == texture.capture }
                        val editor = file?.let { manager.getEditors(it).filterIsInstance<GraphEditor>().firstOrNull() }
                        if (file != null && editor?.locate(event) == true) {
                            manager.openFile(file, true)
                            true
                        } else false
                    }
                    val actions = fragment.versions.capture.analysis.events
                    panel.picture.sourceFor = { event ->
                        val action = actions.getOrNull(actions.binarySearchBy(event) { it.id })
                        action?.shaders?.firstNotNullOfOrNull { key ->
                            val offset = fragment.entryOffsets[key] ?: return@firstNotNullOfOrNull null
                            val path = fragment.versions.matches[key]?.source ?: return@firstNotNullOfOrNull null
                            val file = fragment.files[path]?.file ?: return@firstNotNullOfOrNull null
                            {
                                if (index.snapshot.fragments[texture.capture] === fragment && file.isValid) {
                                    OpenFileDescriptor(project, file, offset).navigate(true)
                                }
                            }
                        }
                    }
                    panel.changed = { changes.value++ }
                    panel.select(texture.selection, texture.request)
                    if (texture.compare) panel.picture.compare()
                    host.add(panel)
                    host.revalidate()
                    host.repaint()
                    changes.collectLatest load@{
                        val request = panel.request?.takeIf { panel.isShowing } ?: return@load
                        val preview = try {
                            session.previews(listOf(request)).getValue(request)
                        } catch (error: IOException) {
                            Preview(failure = (error as? RenderDocException)?.reason ?: Failure.OPEN)
                        }
                        currentCoroutineContext().ensureActive()
                        if (request == panel.request && panel.isShowing) panel.display(preview)
                    }
                }
            }
    }

    override fun getFile() = texture
    override fun getComponent() = host
    override fun getPreferredFocusedComponent() = host
    override fun getName() = message("graph.texture")
    override fun isModified() = false
    override fun isValid() = texture.isValid && job.isActive
    override fun setState(state: FileEditorState) = Unit
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun dispose() = job.cancel()
}
