package slanglsp.editor.rendergraph

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.JComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeIndex

private const val INSPECTOR_ID = "Slang Graph Inspector"
private const val INSPECTOR_VISIBLE = "slang.renderGraph.inspectorVisible"

internal class GraphFile(val capture: String) : LightVirtualFile(
    Path.of(capture).fileName.toString(), PlainTextFileType.INSTANCE, "",
) {
    init {
        isWritable = false
    }
}

@Service(Service.Level.PROJECT)
internal class GraphEditors(private val project: Project, private val scope: CoroutineScope) {
    private fun host() = JBPanelWithEmptyText().apply {
        layout = BorderLayout()
        emptyText.text = message("graph.openPrompt")
    }

    val inspectorHost by lazy { host() }
    val frameHost by lazy { host() }
    private var captures: Content? = null
    private var detailsTab: Content? = null
    private val preferences = PropertiesComponent.getInstance(project)
    private val inspector get() = ToolWindowManager.getInstance(project).getToolWindow(INSPECTOR_ID)
    val inspectorVisible get() = inspector?.let { it.isVisible && it.contentManager.selectedContent === detailsTab } == true

    fun install(manager: ContentManager) {
        fun tab(component: JComponent, title: String): Content {
            val content = manager.factory.createContent(component, title, false)
            content.isCloseable = false
            manager.addContent(content)
            return content
        }
        val browser = CaptureBrowser(project)
        captures = tab(browser, message("graph.captures")).apply {
            setPreferredFocusableComponent(browser.list)
            setDisposer {
                browser.job.cancel()
                captures = null
                detailsTab = null
            }
        }
        detailsTab = tab(inspectorHost, message("graph.details"))
        tab(frameHost, message("graph.frame"))
    }

    init {
        project.messageBus.connect(scope).subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
            private var lastVisible = false

            override fun stateChanged(manager: ToolWindowManager) {
                val window = manager.getToolWindow(INSPECTOR_ID) ?: return
                if (lastVisible == window.isVisible) return
                lastVisible = window.isVisible
                if (inspectorHost.componentCount > 0) {
                    preferences.setValue(INSPECTOR_VISIBLE, lastVisible, true)
                }
            }
        })
    }

    /** Each editor retains its own selection and inspector; only the active one is mounted. */
    fun mountInspector(details: JComponent, frame: JComponent) {
        if (project.isDisposed) return
        if (details.parent !== inspectorHost) {
            inspectorHost.removeAll()
            inspectorHost.add(details)
            frameHost.removeAll()
            frameHost.add(frame)
            frameHost.revalidate()
            frameHost.repaint()
            inspectorHost.revalidate()
            inspectorHost.repaint()
        }
        val window = inspector ?: return
        if (preferences.getBoolean(INSPECTOR_VISIBLE, true) && !window.isVisible) setInspectorVisible(true)
        else if (window.isVisible && window.contentManager.selectedContent === captures) selectDetails(window)
    }

    private fun selectDetails(window: ToolWindow) {
        detailsTab?.let { window.contentManager.setSelectedContent(it) }
    }

    fun setInspectorVisible(visible: Boolean) {
        val window = inspector ?: return
        preferences.setValue(INSPECTOR_VISIBLE, visible, true)
        if (visible) {
            window.show { if (!project.isDisposed && inspectorHost.componentCount > 0) selectDetails(window) }
        } else {
            window.hide()
        }
    }

    fun releaseInspector(details: JComponent) {
        if (details.parent !== inspectorHost) return
        inspectorHost.remove(details)
        frameHost.removeAll()
        for (host in listOf(inspectorHost, frameHost)) {
            host.revalidate()
            host.repaint()
        }
    }

    fun observe(block: suspend CoroutineScope.() -> Unit) = scope.launch(Dispatchers.EDT, block = block)

    fun show() {
        val window = inspector ?: return
        window.activate {
            if (!project.isDisposed) captures?.let { window.contentManager.setSelectedContent(it, true) }
        }
    }

    fun open(path: String) {
        if (path !in project.service<RuntimeIndex>().snapshot.fragments) return
        val manager = FileEditorManager.getInstance(project)
        val existing = manager.openFiles.firstOrNull { it is GraphFile && it.capture == path }
        manager.openFile(existing ?: GraphFile(path), true, true)
        if (inspector?.isVisible == true) setInspectorVisible(true)
    }
}
