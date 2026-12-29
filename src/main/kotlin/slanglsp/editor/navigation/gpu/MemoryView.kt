package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiFile
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TableSpeedSearch
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import slanglsp.SlangBundle.message
import slanglsp.editor.documentation.LayoutMember
import slanglsp.editor.documentation.structLayoutDetails

internal class MemoryView : JBTable() {
    init {
        setShowGrid(false)
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        getAccessibleContext().accessibleName = message("vision.memoryTab")
        setDefaultRenderer(Any::class.java, object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(
                table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ) {
                val style = if (!selected && member(row)?.name == null) {
                    SimpleTextAttributes.GRAYED_ATTRIBUTES
                } else SimpleTextAttributes.REGULAR_ATTRIBUTES
                append(value?.toString().orEmpty(), style)
            }
        })
        TableSpeedSearch.installOn(this)
    }

    private fun member(row: Int): LayoutMember? {
        if (row < 0) return null
        return (model as? LayoutRows)?.members?.getOrNull(convertRowIndexToModel(row))
    }

    fun display(members: List<LayoutMember>) {
        model = LayoutRows(members)
        columnModel.getColumn(0).preferredWidth = JBUI.scale(180)
        columnModel.getColumn(1).preferredWidth = JBUI.scale(100)
        columnModel.getColumn(2).preferredWidth = JBUI.scale(100)
    }

    private class LayoutRows(val members: List<LayoutMember>) : AbstractTableModel() {
        private val names = listOf(message("vision.field"), message("vision.offset"), message("vision.sizeBytes"))
        override fun getColumnCount() = names.size
        override fun getColumnName(column: Int) = names[column]
        override fun getRowCount() = members.size
        override fun getValueAt(row: Int, column: Int): String {
            val item = members[row]
            return when (column) {
                0 -> item.name ?: message("vision.padding")
                1 -> item.offset.toString()
                else -> item.size.toString()
            }
        }
    }
}

internal class ShowMemoryLayout : IntentionAction {
    override fun getText() = message("vision.memory")
    override fun getFamilyName() = text
    override fun startInWriteAction() = false

    override fun isAvailable(project: Project, editor: Editor, file: PsiFile) =
        file.atCaret(editor)?.let(::structLayoutDetails) != null

    override fun invoke(project: Project, editor: Editor, file: PsiFile) {
        val name = file.atCaret(editor) ?: return
        val layout = structLayoutDetails(name) ?: return
        val table = MemoryView().apply {
            display(layout.members)
            preferredScrollableViewportSize = Dimension(preferredSize.width, rowHeight * rowCount.coerceAtMost(12))
        }
        val pane = JBScrollPane(table).apply { border = JBUI.Borders.empty(4, 6) }
        JBPopupFactory.getInstance().createComponentPopupBuilder(pane, table)
            .setTitle(message("vision.layoutTitle", name.text))
            .setResizable(true)
            .setMovable(true)
            .setRequestFocus(true)
            .createPopup()
            .showInBestPositionFor(editor)
    }
}
