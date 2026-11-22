package slanglsp.editor.navigation

import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Font
import java.awt.image.BufferedImage
import javax.swing.ImageIcon
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.DefaultTableModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class UsagePositionColumnTest {
    @Test
    fun removesTheInvisibleCodeIconAndItsPaddingButKeepsVisibleIcons() = runInEdtAndWait {
        val table = JTable(2, 4)
        val icon = ImageIcon(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB))
        val attributes = SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
        val code = table.columnModel.getColumn(3)
        code.cellRenderer = { _, _, _, _, row, _ ->
            JPanel().apply {
                add(SimpleColoredComponent().apply {
                    this.icon = if (row == 0) EmptyIcon.ICON_16 else icon
                    append("")
                    appendTextPadding(JBUI.scale(21))
                    append("code", attributes)
                })
            }
        }

        fun codeText(row: Int): SimpleColoredComponent =
            (table.prepareRenderer(table.getCellRenderer(row, 3), row, 3) as JPanel)
                .getComponent(0) as SimpleColoredComponent

        val originalWidth = codeText(0).preferredSize.width
        UsagePositionColumn.fit(table)

        val compact = codeText(0)
        assertNull(compact.icon)
        assertTrue(originalWidth - compact.preferredSize.width >= JBUI.scale(16))
        val fragments = compact.iterator()
        assertEquals("code", fragments.next())
        assertEquals(attributes, fragments.textAttributes)
        assertSame(icon, codeText(1).icon)
    }

    @Test
    fun fitsTheWidestRenderedPositionAndShrinksWhenItIsRemoved() = runInEdtAndWait {
        val data = DefaultTableModel(arrayOf("Flag", "File", "Position", "Code"), 0)
        val table = JTable(data)
        val position = table.columnModel.getColumn(2)
        val code = table.columnModel.getColumn(3)
        val codePreferredWidth = code.preferredWidth
        position.cellRenderer = { source, value, _, _, _, _ ->
            JLabel(value?.toString()).apply {
                font = source.font.deriveFont(Font.ITALIC)
                if (value == null) {
                    preferredSize = Dimension(0, 0)
                }
            }
        }

        fun renderedWidth(row: Int): Int =
            table.prepareRenderer(table.getCellRenderer(row, 2), row, 2).preferredSize.width + table.intercellSpacing.width

        data.addRow(arrayOf("", "test.slang", "(7; 3)", "code"))
        data.addRow(arrayOf("", "test.slang", "(1200; 500)", "much longer code content"))
        data.addRow(arrayOf("", "", null, "search in progress"))

        UsagePositionColumn.fit(table)
        val widest = renderedWidth(1)
        assertEquals(widest, position.width)

        data.removeRow(1)
        UsagePositionColumn.fit(table)
        assertTrue(position.width < widest)
        assertEquals(renderedWidth(0), position.width)
        assertEquals(position.width, position.preferredWidth)
        assertEquals(codePreferredWidth, code.preferredWidth)
    }
}
