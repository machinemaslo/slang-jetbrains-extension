package slanglsp.editor.rendergraph

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.Icon
import javax.swing.DefaultListCellRenderer
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.editor.actions.renderdoc.CaptureImportTasks
import slanglsp.editor.actions.renderdoc.CaptureLaunch
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureStatus
import slanglsp.settings.project.GpuConfigurable

internal data class CaptureRow(
    val path: String,
    val label: String,
    val detail: String,
    val imported: Boolean,
    val ready: Boolean,
    val busy: Boolean,
) {
    override fun toString() = "$label $detail $path"
}

internal class CaptureBrowser(private val project: Project) : JPanel(BorderLayout()) {
    val list = JBList<CaptureRow>()
    val job: Job
    private val registry = project.service<CaptureRegistry>()
    private val editors = project.service<GraphEditors>()

    private fun selectedAction(
        title: String,
        icon: Icon,
        available: (CaptureRow) -> Boolean,
        run: (CaptureRow) -> Unit,
    ) = object : DumbAwareAction(title, title, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        private fun selection() = list.selectedValue?.takeIf {
            ProjectTrust.isTrusted(project) && !it.busy && it.path !in registry.state.disabled && available(it)
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selection() != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            selection()?.let(run)
        }
    }

    private fun open(row: CaptureRow) {
        val state = registry.state
        if (!ProjectTrust.isTrusted(project) || row.path in state.disabled || row.busy) return
        if (row.ready && row.path in state.captures && state.statuses[row.path] == CaptureStatus.READY.name) {
            editors.open(row.path)
        } else if (!row.imported && row.path !in state.captures) {
            project.service<CaptureImportTasks>().start(listOf(Path.of(row.path)))
        }
    }

    private fun captureRenderer(): ListCellRenderer<CaptureRow> {
        val colors = DefaultListCellRenderer()
        val group = JBLabel().apply {
            font = JBFont.medium().asBold()
            border = JBUI.Borders.empty(10, 12, 4, 12)
            foreground = neutral
        }
        val icon = JBLabel()
        val title = JBLabel().apply { font = inspectorFont }
        val subtitle = JBLabel().apply { font = secondaryFont }
        val row = SelectionRow(gap = 8, inset = 4).apply {
            border = JBUI.Borders.empty(6, 12)
            add(icon, BorderLayout.WEST)
            add(JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                isOpaque = false
                add(title, BorderLayout.NORTH)
                add(subtitle)
            })
        }
        val cell = JPanel(BorderLayout()).apply {
            add(group, BorderLayout.NORTH)
            add(row)
        }
        return ListCellRenderer { source, item, index, selected, focused ->
            val style = colors.getListCellRendererComponent(source, "", index, selected, focused)
            cell.background = source.background
            group.isVisible = index == 0 || index > 0 && source.model.getElementAt(index - 1).imported != item.imported
            group.text = message(if (item.imported) "gpu.project" else "gpu.DISCOVERED")
            icon.icon = if (item.imported) AllIcons.Actions.ViewAsImage else AllIcons.FileTypes.Any_type
            row.background = style.background
            row.selected = selected
            title.foreground = style.foreground
            title.text = item.label
            subtitle.foreground = if (selected) style.foreground else neutral
            subtitle.text = item.detail
            cell.accessibleContext.accessibleName = "${item.label} ${item.detail}"
            cell
        }
    }

    init {
        list.accessibleContext.accessibleName = message("gpu.project")
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.emptyText.text = message("graph.empty")
        list.cellRenderer = captureRenderer()
        ListSpeedSearch.installOn(list)
        list.registerKeyboardAction(
            { list.selectedValue?.let(::open) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED,
        )
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index >= 0 && list.getCellBounds(index, index).contains(e.point)) open(list.model.getElementAt(index))
            }
        })

        val manager = ActionManager.getInstance()
        val commands = listOf("Slang.ImportCapture", "Slang.RunCapture").map { id ->
            val action = manager.getAction(id)
            list.emptyText.appendLine(message("action.$id.text"), SimpleTextAttributes.LINK_ATTRIBUTES) {
                manager.tryToExecute(action, null, list, "Slang.RenderDoc.Captures", true)
            }
            action
        }
        val refresh = selectedAction(message("graph.reanalyze"), AllIcons.Actions.Refresh, { it.imported }) {
            project.service<CaptureImportTasks>().start(listOf(Path.of(it.path)), refresh = true)
        }
        val actions = DefaultActionGroup().apply {
            commands.forEach { add(it) }
            add(refresh)
            add(DumbAwareAction.create(message("gpu.title"), AllIcons.General.Settings) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, GpuConfigurable::class.java)
            })
        }
        val toolbar = manager.createActionToolbar("Slang.RenderDoc.Captures", actions, true)
        toolbar.targetComponent = list
        add(toolbar.component, BorderLayout.NORTH)
        val menu = DefaultActionGroup().apply {
            add(selectedAction(message("graph.openCapture"), AllIcons.Actions.PreviewDetails, { it.ready }, ::open))
            add(selectedAction(message("graph.importSelected"), AllIcons.General.Add, { !it.imported }, ::open))
            add(refresh)
            add(selectedAction(message("graph.openExternal"), AllIcons.Actions.MenuOpen, { it.imported }) {
                project.service<CaptureLaunch>().open(Path.of(it.path))
            })
            addSeparator()
            add(selectedAction(message("graph.removeSelected"), AllIcons.General.Remove, { it.imported }) {
                registry.remove(it.path)
            })
        }
        PopupHandler.installPopupMenu(list, menu, "Slang.RenderDoc.CaptureMenu")
        add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)

        job = editors.observe {
            combine(project.service<RuntimeIndex>().snapshots, registry.statusChanges, registry.changes) { snapshot, _, _ ->
                snapshot
            }.collect { snapshot ->
                val state = registry.state
                val paths = (state.captures.keys + registry.status.keys)
                    .sortedWith(compareBy({ it !in state.captures }, { it }))
                val names = paths.associateWith { Path.of(it).fileName.toString() }
                val counts = names.values.groupingBy { it }.eachCount()
                val selected = list.selectedValue?.path
                val base = project.basePath?.let { Path.of(it) }
                val rows = paths.map { path ->
                    val name = names.getValue(path)
                    val file = Path.of(path)
                    val relative = if (base != null && file.startsWith(base)) base.relativize(file) else file
                    val label = if (counts[name] == 1) name else relative.toString()
                    val data = snapshot.fragments[path]?.takeIf { it.digest == state.captures[path] }?.versions?.capture
                    val status = registry.status[path]?.name ?: state.statuses[path]
                    val detail = when {
                        path in state.disabled -> message("gpu.disabled")
                        status == CaptureStatus.DISCOVERED.name -> relative.parent?.toString() ?: message("graph.importSelected")
                        status != null && status != CaptureStatus.READY.name -> message("gpu.$status")
                        data == null -> message("graph.unavailable")
                        else -> message("graph.summary", data.header.api, data.drawCount, data.dispatchCount)
                    }
                    val ready = data != null && status == CaptureStatus.READY.name && path !in state.disabled
                    CaptureRow(path, label, detail, path in state.captures, ready, status == CaptureStatus.ANALYZING.name)
                }
                list.setListData(rows.toTypedArray())
                val previous = rows.indexOfFirst { it.path == selected }
                list.selectedIndex = if (previous >= 0) previous else rows.indexOfFirst { it.ready }
            }
        }
    }
}
