package slanglsp.editor.rendergraph

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.ReplayRow

internal class HistoryEntry(
    val event: Long,
    val title: String,
    val details: List<Pair<String, String>>,
    val source: (() -> Unit)? = null,
) {
    override fun toString() = "#$event  $title"
}

internal fun pixelEntries(rows: List<ReplayRow>, source: (Long) -> (() -> Unit)?) = rows.map {
    val tests = it.cells.firstOrNull().orEmpty()
    HistoryEntry(it.event, if (tests == "Passed") message("graph.passed") else tests, listOf(
        message("graph.pre") to (it.cells.getOrNull(1) ?: "—"),
        message("graph.post") to (it.cells.getOrNull(2) ?: "—"),
    ), source(it.event))
}

internal class EventHistory(private val locate: (Long) -> Boolean) : JPanel(BorderLayout()) {
    val events = JBList<HistoryEntry>()
    private val notice = JBLabel()
    private val details = inspectorProperties { border = JBUI.Borders.empty(4, 10) }

    init {
        events.selectionMode = ListSelectionModel.SINGLE_SELECTION
        events.accessibleContext.accessibleName = message("graph.history")
        events.cellRenderer = textListCellRenderer { row: HistoryEntry? -> row?.toString().orEmpty() }
        events.addListSelectionListener {
            notice.text = ""
            details.removeAll()
            events.selectedValue?.let { row ->
                row.details.forEach { (key, value) -> details.add(inspectorProperty(key, value)) }
                row.source?.let { open -> details.add(ActionLink(message("graph.open")) { open() }) }
            }
            details.revalidate()
            details.repaint()
        }
        events.registerKeyboardAction({ activate() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
        events.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val index = events.locationToIndex(e.point)
                if (index >= 0 && events.getCellBounds(index, index).contains(e.point)) activate()
            }
        })
        add(JBScrollPane(events))
        add(JPanel(BorderLayout()).apply {
            add(details)
            add(notice, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
    }

    fun display(entries: List<HistoryEntry>) {
        notice.text = ""
        events.setListData(entries.sortedBy { it.event }.toTypedArray())
        if (entries.isNotEmpty()) events.selectedIndex = 0
    }

    private fun activate() {
        val event = events.selectedValue?.event ?: return
        if (!locate(event)) notice.text = message("graph.outside", event.toString())
    }
}
