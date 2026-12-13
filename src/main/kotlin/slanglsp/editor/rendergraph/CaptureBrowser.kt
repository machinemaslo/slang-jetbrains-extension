package slanglsp.editor.rendergraph

import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.editor.actions.renderdoc.chooseCaptures
import slanglsp.gpu.RuntimeIndex
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureStatus
import slanglsp.settings.project.GpuConfigurable

internal data class CaptureRow(val path: String, val label: String, val ready: Boolean)

internal class CaptureBrowser(project: Project) : JPanel(BorderLayout()) {
    val list = JBList<CaptureRow>()
    val job: Job

    init {
        val editors = project.service<GraphEditors>()
        border = JBUI.Borders.empty(12)
        list.accessibleContext.accessibleName = message("gpu.project")
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.fixedCellHeight = maxOf(JBUI.scale(32), list.getFontMetrics(list.font).height + JBUI.scale(8))
        list.emptyText.text = message("graph.empty")
        list.cellRenderer = textListCellRenderer { row: CaptureRow? -> row?.label.orEmpty() }
        fun open() {
            list.selectedValue?.takeIf { it.ready }?.let { editors.open(it.path) }
        }
        val openButton = JButton(message("graph.openCapture")).apply {
            isEnabled = false
            addActionListener { open() }
        }
        list.addListSelectionListener { openButton.isEnabled = list.selectedValue?.ready == true }
        list.registerKeyboardAction(
            { open() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED,
        )
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index >= 0 && list.getCellBounds(index, index).contains(e.point)) open()
            }
        })
        val controls = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(12), JBUI.scale(8))).apply {
            add(openButton)
            add(ActionLink(message("action.Slang.ImportCapture.text")) {
                chooseCaptures(project)
            }.apply { isEnabled = ProjectTrust.isTrusted(project) })
            add(ActionLink(message("gpu.title")) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, GpuConfigurable::class.java)
            })
        }
        add(JBLabel(message("gpu.project")).apply { border = JBUI.Borders.emptyBottom(8) }, BorderLayout.NORTH)
        add(JBScrollPane(list), BorderLayout.CENTER)
        add(controls, BorderLayout.SOUTH)

        val registry = project.service<CaptureRegistry>()
        job = editors.observe {
            combine(project.service<RuntimeIndex>().snapshots, registry.statusChanges) { snapshot, _ -> snapshot }
                .collect { snapshot ->
                    val state = registry.state
                    val paths = (state.captures.keys + registry.status.keys).sorted()
                    val names = paths.associateWith { Path.of(it).fileName.toString() }
                    val counts = names.values.groupingBy { it }.eachCount()
                    val selected = list.selectedValue?.path
                    val rows = paths.map { path ->
                        val name = names.getValue(path)
                        val label = if (counts[name] == 1) name else path
                        val data = snapshot.fragments[path]?.versions?.capture
                        val status = registry.status[path]?.name ?: state.statuses[path]
                        val detail = when {
                            path in state.disabled -> message("gpu.disabled")
                            status != null && status != CaptureStatus.READY.name -> message("gpu.$status")
                            data == null -> message("graph.unavailable")
                            else -> message("graph.summary", data.header.api, data.drawCount, data.dispatchCount)
                        }
                        val ready = data != null && (status == null || status == CaptureStatus.READY.name)
                        CaptureRow(path, "$label   ·   $detail", ready)
                    }
                    list.setListData(rows.toTypedArray())
                    val previous = rows.indexOfFirst { it.path == selected }
                    list.selectedIndex = if (previous >= 0) previous else rows.indexOfFirst { it.ready }
                }
        }
    }
}
