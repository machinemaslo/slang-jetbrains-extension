package slanglsp.editor.rendergraph

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.ui.components.JBLabel
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.actions.renderdoc.GraphViewer
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.frameGraph
import slanglsp.gpu.graph.layout
import slanglsp.gpu.graph.project
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.TexturePreviews

internal class GraphEditor(project: Project, private val graphFile: GraphFile) : UserDataHolderBase(), FileEditor {
    private val diagram = Diagram(project, graphFile.capture)
    private val job = diagram.job

    fun locate(event: Long): Boolean {
        val surface = diagram.canvas ?: return false
        val id = NodeId.Operation(event)
        if (!surface.containsCard(id)) return false
        surface.reveal(id)
        return true
    }

    override fun getFile() = graphFile
    override fun getComponent(): JComponent = diagram
    override fun getPreferredFocusedComponent(): JComponent = diagram.canvas ?: component
    override fun getName() = message("graph.title")
    override fun isModified() = false
    override fun isValid() = graphFile.isValid && job.isActive
    override fun setState(state: FileEditorState) = Unit
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun selectNotify() {
        diagram.mountInspector()
    }

    override fun deselectNotify() {
        diagram.releaseInspector()
    }

    override fun dispose() {
        diagram.releaseInspector()
        job.cancel()
    }
}

private class Diagram(project: Project, path: String) : JPanel(BorderLayout()) {
    private val editors = project.service<GraphEditors>()
    private val index = project.service<RuntimeIndex>()
    private val view = JPanel(BorderLayout())
    private val details = JPanel(BorderLayout())
    private val frame = JPanel(BorderLayout())
    private val options = MutableStateFlow(GraphView(GraphMode.SHADERS))
    fun mountInspector() = editors.mountInspector(details, frame)
    fun releaseInspector() = editors.releaseInspector(details)

    var canvas: GraphCanvas? = null
        private set

    private val toolbar = GraphToolbar(view, editors, options, { canvas }) {
        index.snapshot.fragments[path]?.let { project.service<GraphViewer>().show(path, it) }
    }

    init {
        isFocusable = true
        add(toolbar.component, BorderLayout.NORTH)
        add(view, BorderLayout.CENTER)
    }

    val job = editors.observe {
        index.snapshots.map { it.fragments[path] }.distinctUntilChanged().collectLatest { fragment ->
            canvas = null
            toolbar.reset(fragment != null)
            details.removeAll()
            frame.removeAll()
            view.removeAll()
            val label = if (fragment == null) message("graph.unavailable") else message("graph.loading")
            val status = JBLabel(label, SwingConstants.CENTER)
            view.add(status)
            val inspectorStatus = JBLabel(label, SwingConstants.CENTER)
            details.add(inspectorStatus)
            val frameStatus = JBLabel(label, SwingConstants.CENTER)
            frame.add(frameStatus)
            frame.revalidate()
            frame.repaint()
            details.revalidate()
            details.repaint()
            revalidate()
            repaint()
            if (fragment == null) return@collectLatest
            val probable = project.service<CaptureRegistry>().state.probable
            val initial = options.value
            val (scene, model) = withContext(Dispatchers.Default) {
                val check = { coroutineContext.ensureActive() }
                val graph = frameGraph(fragment.versions, probable, check)
                val visual = graph.project(initial, check)
                GraphScene(graph, layout(visual, check), fragment, visual) to ShaderReviewModel(fragment, graph)
            }
            if (index.snapshot.fragments[path] !== fragment) return@collectLatest
            if (scene.cards.isEmpty()) {
                status.text = message("graph.noEvents")
                inspectorStatus.text = status.text
                frameStatus.text = status.text
                return@collectLatest
            }
            val inspector = GraphInspector(project, path, fragment, scene)
            val surface = GraphCanvas(scene, toolbar::zoomChanged, inspector::select, inspector::navigate)
            surface.openSource = inspector::open
            surface.showInspector = { editors.setInspectorVisible(true) }
            surface.review = model
            inspector.review = model
            surface.focusNote = inspector::refreshEvidence
            surface.thumbnails = toolbar.thumbnails
            surface.toggleGroup = { id ->
                val current = options.value
                val expanded = current.expanded
                options.value = current.copy(expanded = if (id in expanded) expanded - id else expanded + id)
            }
            surface.inspectGroup = { group, slot ->
                val uniform = slot?.let(group.uniforms::get)
                if (uniform != null) inspector.select(uniform.id, null) else inspector.selectGroup(group, slot)
                editors.setInspectorVisible(true)
            }
            inspector.reveal = surface::reveal
            view.removeAll()
            view.add(GraphViewport(surface))
            details.removeAll()
            details.add(inspector)
            details.revalidate()
            details.repaint()
            canvas = surface
            toolbar.refresh()
            revalidate()
            repaint()
            if (isFocusOwner) surface.requestFocusInWindow()
            coroutineScope {
                val source = project.service<TexturePreviews>()
                val session = InspectionSession(this, source, path, fragment.digest)
                frame.removeAll()
                frame.add(inspector.attach(session, surface).apply {
                    reviewMatches = { notes ->
                        if (index.snapshot.fragments[path] === fragment) {
                            model.updateMatches(notes)
                            surface.refreshFindings()
                            toolbar.refresh()
                        }
                    }
                })
                frame.revalidate()
                frame.repaint()
                launch {
                    options.dropWhile { it == initial }.collectLatest { requested ->
                        val next = if (requested == initial) scene else withContext(Dispatchers.Default) {
                            val check = { coroutineContext.ensureActive() }
                            val visual = scene.graph.project(requested, check)
                            GraphScene(scene.graph, layout(visual, check), fragment, visual)
                        }
                        surface.relayout(next)
                    }
                }
                GraphPreviews(source, path, scene, surface, inspector.image).observe()
            }
        }
    }
}
