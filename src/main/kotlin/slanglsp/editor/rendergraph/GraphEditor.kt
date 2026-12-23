package slanglsp.editor.rendergraph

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
import slanglsp.SlangBundle.message

internal class GraphEditor(project: Project, private val graphFile: GraphFile) : UserDataHolderBase(), FileEditor {
    private val coordinator = GraphCoordinator(project, graphFile.capture)
    private val diagram = Diagram(coordinator)
    private val job = coordinator.observe(diagram)

    fun locate(event: Long) = coordinator.locate(event)

    override fun getFile() = graphFile
    override fun getComponent(): JComponent = diagram
    override fun getPreferredFocusedComponent(): JComponent = coordinator.canvas ?: component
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

internal class Diagram(private val coordinator: GraphCoordinator) : JPanel(BorderLayout()) {
    private val view = JPanel(BorderLayout())
    private val details = JPanel(BorderLayout())
    private val frame = JPanel(BorderLayout())
    val toolbar = GraphToolbar(view, coordinator.editors, coordinator.options, { coordinator.canvas }, coordinator::events)

    init {
        isFocusable = true
        add(toolbar.component, BorderLayout.NORTH)
        add(view, BorderLayout.CENTER)
    }

    fun mountInspector() = coordinator.editors.mountInspector(details, frame)
    fun releaseInspector() = coordinator.editors.releaseInspector(details)

    private fun JPanel.replace(content: JComponent) {
        removeAll()
        add(content)
        revalidate()
        repaint()
    }

    fun status(text: String) {
        for (host in listOf(view, details, frame)) host.replace(JBLabel(text, SwingConstants.CENTER))
    }

    fun display(canvas: GraphCanvas, inspector: GraphInspector, report: FramePanel) {
        view.replace(GraphViewport(canvas))
        details.replace(inspector)
        frame.replace(report)
        toolbar.refresh()
        if (isFocusOwner) canvas.requestFocusInWindow()
    }
}
