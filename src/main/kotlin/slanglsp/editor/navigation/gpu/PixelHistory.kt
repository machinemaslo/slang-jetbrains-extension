package slanglsp.editor.navigation.gpu

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Point
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel
import slanglsp.SlangBundle.message
import slanglsp.gpu.model.SourceLocation
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ReplayRow

internal fun CaptureChoice.navigate(project: Project, location: SourceLocation) {
    if (project.isDisposed || !current(project)) return
    val file = fragment.files[location.path]?.file ?: return
    if (file.isValid) OpenFileDescriptor(project, file, location.offset).navigate(true)
}

internal class PixelHistory(
    private val project: Project, private val choice: CaptureChoice, owner: Disposable,
) : JPanel(BorderLayout()) {
    private val request = InspectionRequest(project, owner)
    private val title = JBLabel()
    private val source = JButton(message("vision.entrySource"))
    private var rows = emptyList<ReplayRow>()

    private fun entry(index: Int): SourceLocation? {
        val id = rows.getOrNull(index)?.event ?: return null
        val event = choice.fragment.byEvent[id] ?: return null
        val shader = event.shaders.singleOrNull { choice.fragment.frame.shaders[it]?.stage == "Pixel" }
        return choice.fragment.entries[shader]
    }

    private val model = object : AbstractTableModel() {
        private val headers = listOf(message("vision.entrySource"), message("vision.result"),
            message("vision.prior"), message("vision.after"))

        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getRowCount() = rows.size
        override fun getValueAt(row: Int, column: Int): String {
            val item = rows[row]
            return if (column == 0) "#${item.event} " + entry(row)?.path?.substringAfterLast('/').orEmpty()
            else item.cells.getOrNull(column - 1).orEmpty()
        }
    }

    private val table = JBTable(model)

    init {
        isVisible = false
        table.accessibleContext.accessibleName = message("vision.pixelHistory")
        table.selectionModel.addListSelectionListener { source.isEnabled = entry(table.selectedRow) != null }
        source.addActionListener { entry(table.selectedRow)?.let { choice.navigate(project, it) } }
        add(JPanel(BorderLayout()).apply {
            add(title)
            add(source, BorderLayout.WEST)
            add(JButton(message("vision.close")).apply { addActionListener { clear() } }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JBScrollPane(table).apply { preferredSize = JBUI.size(600, 145) })
    }

    fun clear() {
        request.cancel()
        isVisible = false
        source.isEnabled = false
        rows = emptyList()
        model.fireTableDataChanged()
    }

    fun load(image: ImageRequest, point: Point) {
        clear()
        isVisible = true
        title.text = message("vision.reading")
        val query = ReplayQuery(QueryKind.HISTORY, image, x = point.x, y = point.y)
        request.load(choice, title::setText, { choice.detail(project, query) }) {
            rows = it.rows
            model.fireTableDataChanged()
            title.text = "${message("vision.pixelHistory")} (${point.x}, ${point.y}) · ${rows.size}"
        }
    }
}
