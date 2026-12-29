package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.inlay.SelectedEvent
import slanglsp.renderdoc.Dimensions
import slanglsp.renderdoc.PipelineGroup
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayData
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ReplayRow

internal fun Dimensions.summary(threads: Dimensions?): String = buildList {
    add(message("vision.groups", this@summary))
    if (threads != null) add(message("vision.threads", threads))
    invocations(threads)?.let { add(message("vision.invocations", it)) }
}.joinToString(" · ")

private fun ReplayData.pipelineTree(): DefaultMutableTreeNode {
    val root = DefaultMutableTreeNode()
    groups?.let { root.add(DefaultMutableTreeNode(it.summary(threads))) }
    for ((group, fields) in properties.groupBy { it.group }) {
        val title = when (group) {
            PipelineGroup.STATE -> message("vision.stages")
            PipelineGroup.RASTER -> message("vision.raster")
            PipelineGroup.DEPTH -> message("vision.depth")
            PipelineGroup.BLEND -> message("vision.blend")
            PipelineGroup.TARGETS -> message("vision.targets")
            PipelineGroup.LAYOUT -> message("vision.layout")
            PipelineGroup.BINDINGS -> message("vision.bindings")
            PipelineGroup.CONSTANTS -> message("vision.constants")
        }
        val branch = DefaultMutableTreeNode(title)
        for ((_, label, values) in fields) {
            branch.add(DefaultMutableTreeNode("$label    ${values.joinToString(" · ")}"))
        }
        root.add(branch)
    }
    return root
}

internal fun showPipeline(editor: Editor, choice: CaptureChoice) {
    pipelinePopup(editor, choice)?.showInBestPositionFor(editor)
}

internal fun pipelinePopup(editor: Editor, choice: CaptureChoice): JBPopup? {
    val project = editor.project ?: return null
    if (editor.isDisposed || !choice.current(project)) return null
    val tree = Tree(DefaultTreeModel(DefaultMutableTreeNode())).apply {
        isRootVisible = false
        showsRootHandles = true
        accessibleContext.accessibleName = message("vision.pipeline")
    }
    TreeSpeedSearch.installOn(tree)
    val counters = ComboBox<ReplayRow>().apply {
        isVisible = false
        renderer = textListCellRenderer { it?.cells?.joinToString(" · ").orEmpty() }
        accessibleContext.accessibleName = message("vision.counters")
    }
    val measure = JButton(message("vision.counters")).apply { isEnabled = false }
    val cancel = JButton(message("vision.stop"))
    val status = JBLabel(message("vision.loading"))
    val panel = JPanel(BorderLayout()).apply {
        preferredSize = JBUI.size(670, 410)
        add(JBScrollPane(tree))
        add(JPanel(WrapLayout(FlowLayout.LEADING)).apply {
            add(counters)
            add(measure)
            add(cancel)
            add(status)
        }, BorderLayout.SOUTH)
    }
    val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, tree)
        .setTitle("${message("vision.pipeline")} · ${choice.label(false)} · ${choice.site.path.substringAfterLast('/')}")
        .setResizable(true).setMovable(true).setRequestFocus(true).createPopup()
    val request = InspectionRequest(project, popup)
    fun finish(text: String) {
        status.text = text
        measure.isEnabled = true
        counters.isEnabled = true
        cancel.isVisible = false
    }
    counters.addActionListener { status.text = "" }
    choice.watch(project, popup, popup::cancel)
    cancel.addActionListener {
        request.cancel()
        finish("")
    }
    measure.addActionListener {
        val counter = counters.selectedItem as? ReplayRow
        val query = if (counter == null) ReplayQuery(QueryKind.COUNTERS)
            else ReplayQuery(QueryKind.MEASURE, event = choice.event.id, counter = counter.event)
        measure.isEnabled = false
        counters.isEnabled = false
        cancel.isVisible = true
        status.text = message("vision.reading")
        request.load(choice, ::finish, { choice.detail(project, query) }) { data ->
            if (counter == null && data.rows.isNotEmpty()) {
                counters.model = DefaultComboBoxModel(data.rows.toTypedArray())
                counters.isVisible = true
                measure.text = message("vision.measure")
                finish(data.device)
            } else {
                val cells = data.rows.singleOrNull { it.event == choice.event.id }?.cells
                if (cells?.size != 6) {
                    finish(message("vision.unsupported"))
                    return@load
                }
                finish(message("vision.measurement", data.device, cells[3], cells[1], cells[2]))
                if (cells[1] == "Seconds") {
                    val seconds = cells[3].toDoubleOrNull() ?: return@load
                    project.service<SelectedEvent>().measured(choice.fragment, choice.site,
                        message("vision.replayTime", seconds * 1000))
                }
            }
        }
    }
    request.load(choice, ::finish, {
        val detail = choice.detail(project, ReplayQuery(QueryKind.PIPELINE, event = choice.event.id))
        withContext(Dispatchers.Default) { detail.pipelineTree() }
    }) {
        tree.model = DefaultTreeModel(it)
        tree.expandRow(if (choice.event.groups == null) 0 else 1)
        finish("")
    }
    return popup
}
