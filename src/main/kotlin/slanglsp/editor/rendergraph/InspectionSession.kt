package slanglsp.editor.rendergraph

import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import javax.swing.JPanel
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.TexturePreviews

internal class InspectionSession(
    val scope: CoroutineScope,
    private val source: TexturePreviews,
    private val path: String,
    private val digest: String,
) {
    suspend fun query(query: ReplayQuery) = source.inspect(path, digest, query)
    suspend fun previews(requests: List<ImageRequest>) = source.load(path, digest, requests, 65.milliseconds)
}

internal fun inspectionError(error: IOException) = when ((error as? RenderDocException)?.reason) {
    Failure.UNSUPPORTED -> message("graph.unsupported")
    Failure.CHANGED -> message("graph.unavailable")
    Failure.TIMEOUT -> message("renderdoc.import.timeout")
    Failure.UNAVAILABLE, Failure.BINDINGS -> message("renderdoc.import.unavailable")
    else -> message("renderdoc.import.replay")
}

internal class ReportTable : JBTable() {
    var activate: (Int, Int) -> Unit = { _, _ -> }

    init {
        fun open() {
            if (selectedRow >= 0) activate(convertRowIndexToModel(selectedRow), convertColumnIndexToModel(selectedColumn))
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && rowAtPoint(e.point) >= 0) open()
            }
        })
        registerKeyboardAction({ open() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
        autoCreateRowSorter = true
    }

    fun showRows(headers: List<String>, rows: List<List<String>>, numeric: Set<Int> = emptySet()) {
        font = graphCodeFont(JBFont.regular().size2D)
        val metrics = getFontMetrics(font)
        val heading = tableHeader.getFontMetrics(tableHeader.font)
        rowHeight = maxOf(JBUI.scale(24), metrics.height + JBUI.scale(6))
        model = object : AbstractTableModel() {
            override fun getRowCount() = rows.size
            override fun getColumnCount() = headers.size
            override fun getColumnName(column: Int) = headers[column]
            override fun getValueAt(row: Int, column: Int) = rows[row].getOrNull(column).orEmpty()
        }
        autoResizeMode = AUTO_RESIZE_OFF
        val sorter = rowSorter as? TableRowSorter<*>
        for (index in numeric) {
            sorter?.setComparator(index, compareBy<String> { it.toBigDecimalOrNull() })
        }
        for (i in headers.indices) {
            val content = rows.take(24).maxOfOrNull { metrics.stringWidth(it.getOrNull(i).orEmpty()) } ?: 0
            val width = maxOf(heading.stringWidth(headers[i]) + JBUI.scale(30), content + JBUI.scale(16))
            columnModel.getColumn(i).preferredWidth = width.coerceIn(JBUI.scale(85), JBUI.scale(460))
        }
    }
}

/** Every operation belongs to the current editor snapshot and the visible tab. */
internal open class ReportPanel(private val session: InspectionSession) : JPanel(BorderLayout()) {
    val table by lazy { ReportTable() }
    val scroll = inspectorScroll()
    val actions = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(8), JBUI.scale(3)))
    val status = JBLabel().apply {
        font = secondaryFont
        foreground = neutral
        border = JBUI.Borders.empty(0, 12)
    }
    private var job: Job? = null
    private val cancel = inspectorLink(message("graph.cancel")) { stop() }
    var onShow: () -> Unit = {}

    init {
        cancel.isVisible = false
        actions.add(cancel)
        add(actions, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (isShowing) {
                    if (scroll.viewport.view == null) showContent(table)
                    onShow()
                } else stop()
            }
        }
    }

    fun showContent(component: JComponent) {
        scroll.setViewportView(component)
    }

    protected fun stop() {
        job?.cancel()
        if (cancel.isVisible) status.text = ""
        cancel.isVisible = false
    }

    fun runTask(block: suspend InspectionSession.() -> Unit) {
        stop()
        cancel.isVisible = true
        status.text = message("graph.working")
        job = session.scope.launch {
            try {
                delay(45.milliseconds)
                session.block()
            } catch (error: IOException) {
                ensureActive()
                status.text = inspectionError(error)
            } finally {
                if (coroutineContext[Job] === job) cancel.isVisible = false
            }
        }
    }
}
