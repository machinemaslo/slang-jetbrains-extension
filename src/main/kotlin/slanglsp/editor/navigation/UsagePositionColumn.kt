package slanglsp.editor.navigation

import com.intellij.find.actions.ShowUsagesAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBInsets
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.beans.PropertyChangeListener
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.TableModelListener
import javax.swing.table.TableCellRenderer
import javax.swing.table.TableModel
import slanglsp.language.SlangFileType

/** Also handles Show Usages invoked directly from the Slang editor, not just through Ctrl-click. */
internal class UsagePositionColumnListener : AnActionListener {
    override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
        if (ActionManager.getInstance().getId(action) != ShowUsagesAction.ID) {
            return
        }
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        if (editor.isDisposed || !editor.contentComponent.isShowing ||
            FileDocumentManager.getInstance().getFile(editor.document)?.fileType !== SlangFileType) {
            return
        }
        val anchor = JBPopupFactory.getInstance().guessBestPopupLocation(editor)
        UsagePopup.watch(editor, anchor, UsagePositionColumn::install, clearHover = false)
    }
}

internal object UsagePositionColumn {
    // The native Show Usages table has flags, file, location and code columns.
    private const val RESULTS_COLUMNS = 4
    private const val POSITION_COLUMN = 2
    private const val CODE_COLUMN = 3

    fun install(popup: JBPopup) {
        val table = UIUtil.findComponentOfType(popup.content, JTable::class.java) ?: return
        var pending = false
        fun schedule() {
            if (pending) {
                return
            }
            pending = true
            // Run after the IDE applies its default widths to the updated rows.
            SwingUtilities.invokeLater {
                pending = false
                if (!popup.isDisposed && popup.isVisible) {
                    fit(table)
                }
            }
        }

        val rows = TableModelListener { schedule() }
        val model = PropertyChangeListener { event ->
            (event.oldValue as? TableModel)?.removeTableModelListener(rows)
            table.model.addTableModelListener(rows)
            schedule()
        }
        table.model.addTableModelListener(rows)
        table.addPropertyChangeListener("model", model)
        Disposer.register(popup) {
            table.model.removeTableModelListener(rows)
            table.removePropertyChangeListener("model", model)
        }
        schedule()
    }

    fun fit(table: JTable) {
        if (table.columnCount != RESULTS_COLUMNS) {
            return
        }
        val position = table.convertColumnIndexToView(POSITION_COLUMN)
        val code = table.convertColumnIndexToView(CODE_COLUMN)
        if (position < 0 || code < 0) {
            return
        }
        compactRenderer(table, position, ::alignPosition)
        compactRenderer(table, code, ::compactCode)

        // Full-width status rows report a zero preferred width in the location cell.
        val widest = (0 until table.rowCount).maxOfOrNull { row ->
            table.prepareRenderer(table.getCellRenderer(row, position), row, position).preferredSize.width
        } ?: return
        if (widest <= 0) {
            return
        }
        val width = widest + table.intercellSpacing.width
        val column = table.columnModel.getColumn(position)
        column.minWidth = width
        column.maxWidth = width
        column.preferredWidth = width
        column.width = width
    }

    private fun compactRenderer(table: JTable, index: Int, compact: (Component) -> Unit) {
        val column = table.columnModel.getColumn(index)
        val renderer = column.cellRenderer ?: return
        if (renderer !is CompactRenderer) {
            column.cellRenderer = CompactRenderer(renderer, compact)
        }
    }

    private fun alignPosition(component: Component) {
        val panel = component as? JPanel ?: return
        val text = panel.components.singleOrNull() as? SimpleColoredComponent ?: return
        val padding = (text.ipad as? JBInsets)?.unscaled ?: text.ipad
        text.ipad = JBUI.insets(padding.top, padding.left, padding.bottom, 2)
        text.setTextAlign(SwingConstants.LEFT)
    }

    private fun compactCode(component: Component) {
        val panel = component as? JPanel ?: return
        val text = panel.components.firstOrNull() as? SimpleColoredComponent ?: return
        if (text.icon !== EmptyIcon.ICON_16) {
            return
        }
        val fragments = text.iterator()
        if (!fragments.hasNext() || fragments.next().isNotEmpty()) {
            return
        }

        // The native renderer pads the empty first fragment for its invisible icon.
        val code = buildList {
            while (fragments.hasNext()) {
                add(CodeFragment(fragments.next(), fragments.textAttributes, fragments.tag))
            }
        }
        text.clear()
        for (fragment in code) {
            text.append(fragment.text, fragment.attributes, fragment.tag)
        }
        val padding = (text.ipad as? JBInsets)?.unscaled ?: text.ipad
        text.ipad = JBUI.insets(padding.top, 2, padding.bottom, padding.right)
    }

    private data class CodeFragment(val text: String, val attributes: SimpleTextAttributes, val tag: Any?)

    private class CompactRenderer(
        private val delegate: TableCellRenderer,
        private val compact: (Component) -> Unit,
    ) : TableCellRenderer {
        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component = delegate.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column).also(compact)
    }
}
