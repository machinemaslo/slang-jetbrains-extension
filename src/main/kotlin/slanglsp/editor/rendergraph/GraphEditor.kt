package slanglsp.editor.rendergraph

import com.intellij.icons.AllIcons
import com.intellij.ide.setToolTipText
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.beans.PropertyChangeListener
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.actions.renderdoc.GraphViewer
import slanglsp.gpu.Confidence
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.graph.frameGraph
import slanglsp.gpu.graph.layout
import slanglsp.renderdoc.CaptureRegistry

internal class GraphEditor(project: Project, private val graphFile: GraphFile) : UserDataHolderBase(), FileEditor {
    private val browser = if (graphFile.capture == null) CaptureBrowser(project) else null
    private val diagram = graphFile.capture?.let { Diagram(project, it) }
    private val job = browser?.job ?: checkNotNull(diagram).job

    override fun getFile() = graphFile
    override fun getComponent(): JComponent = browser ?: checkNotNull(diagram)
    override fun getPreferredFocusedComponent(): JComponent = browser?.list ?: diagram?.canvas ?: component
    override fun getName() = message("graph.title")
    override fun isModified() = false
    override fun isValid() = graphFile.isValid && job.isActive
    override fun setState(state: FileEditorState) = Unit
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun dispose() = job.cancel()
}

private class Diagram(project: Project, path: String) : JPanel(BorderLayout()) {
    private val editors = project.service<GraphEditors>()
    private val index = project.service<RuntimeIndex>()
    private val view = JPanel(BorderLayout())
    private val details = JPanel(BorderLayout())
    private val percent = ActionLink("100%") { canvas?.actualSize() }
    private val events = ActionLink(message("graph.events")) {
        index.snapshot.fragments[path]?.let { project.service<GraphViewer>().show(path, it) }
    }
    var canvas: GraphCanvas? = null
        private set

    init {
        isFocusable = true
        fun button(icon: Icon, label: String, run: () -> Unit) = ActionLink("") { run() }.apply {
            this.icon = icon
            setToolTipText(HtmlChunk.text(label))
            accessibleContext.accessibleName = label
        }
        val toolbar = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(12), JBUI.scale(6))).apply {
            add(ActionLink(message("gpu.project")) { editors.show() })
            add(events)
            add(button(AllIcons.General.ZoomOut, message("graph.zoomOut")) { canvas?.zoom(1 / 1.2) })
            add(percent.apply { setToolTipText(HtmlChunk.text(message("graph.actual"))) })
            add(button(AllIcons.General.ZoomIn, message("graph.zoomIn")) { canvas?.zoom(1.2) })
            add(button(AllIcons.General.FitContent, message("graph.fit")) { canvas?.fit() })
            add(ActionLink(message("graph.details")) {
                details.isVisible = !details.isVisible
                revalidate()
            })
        }
        val legend = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(12), JBUI.scale(5))).apply {
            for (level in listOf(Confidence.VERIFIED, Confidence.PROBABLE, null)) {
                add(JBLabel(confidenceLabel(level), LineIcon(level), SwingConstants.LEADING))
            }
        }
        add(toolbar, BorderLayout.NORTH)
        add(view, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(details, BorderLayout.CENTER)
            add(legend, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
    }

    val job = editors.observe {
        index.snapshots.map { it.fragments[path] }.distinctUntilChanged().collectLatest { fragment ->
            events.isEnabled = fragment != null
            canvas = null
            details.removeAll()
            view.removeAll()
            val label = if (fragment == null) message("graph.unavailable") else message("graph.loading")
            val status = JBLabel(label, SwingConstants.CENTER)
            view.add(status)
            revalidate()
            repaint()
            if (fragment == null) return@collectLatest
            val probable = project.service<CaptureRegistry>().state.probable
            val scene = withContext(Dispatchers.Default) {
                val check = { coroutineContext.ensureActive() }
                val graph = frameGraph(fragment.versions, probable, check)
                GraphScene(graph, layout(graph, check), fragment)
            }
            if (index.snapshot.fragments[path] !== fragment) return@collectLatest
            if (scene.cards.isEmpty()) {
                status.text = message("graph.noEvents")
                return@collectLatest
            }
            val inspector = GraphInspector(project, path, fragment, scene)
            val surface = GraphCanvas(scene, { percent.text = "$it%" }, inspector::select, inspector::navigate)
            view.removeAll()
            view.add(GraphViewport(surface))
            details.add(inspector)
            canvas = surface
            revalidate()
            repaint()
            if (isFocusOwner) surface.requestFocusInWindow()
        }
    }
}

private class LineIcon(private val level: Confidence?) : Icon {
    override fun getIconWidth() = JBUI.scale(28)
    override fun getIconHeight() = JBUI.scale(12)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val line = g.create() as Graphics2D
        try {
            line.color = edgeColor(level)
            line.stroke = edgeStroke()
            line.drawLine(x, y + iconHeight / 2, x + iconWidth, y + iconHeight / 2)
        } finally {
            line.dispose()
        }
    }
}
