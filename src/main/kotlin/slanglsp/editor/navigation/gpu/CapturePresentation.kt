package slanglsp.editor.navigation.gpu

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import javax.swing.JList
import slanglsp.SlangBundle.message

/** Keep a searchable, accessible name even when the popup paints separate fragments. */
internal class CaptureRow(
    val name: String,
    val values: List<String> = emptyList(),
) {
    override fun toString() = (listOf(name) + values).joinToString(" ")

    fun render(cell: SimpleColoredComponent) {
        cell.append(name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
        for ((index, value) in values.withIndex()) {
            if (value.isBlank()) continue
            cell.append(if (index == 0) "  " else "   ")
            val split = value.indexOf(" → ")
            if (split >= 0) {
                cell.append(value.substring(0, split + 3), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                cell.append(value.substring(split + 3), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            } else {
                cell.append(value, when {
                    value == message("vision.write") -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                    index == 0 -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                    else -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                })
            }
        }
    }
}

internal fun <T> captureRenderer(row: (T) -> CaptureRow) = object : ColoredListCellRenderer<T>() {
    override fun customizeCellRenderer(list: JList<out T>, value: T?, index: Int, selected: Boolean, hasFocus: Boolean) {
        if (value == null) return
        val item = row(value)
        item.render(this)
    }
}

internal fun capturePopup(title: String, items: List<Int>, presentation: (Int) -> CaptureRow, choose: (Int) -> Unit) =
    JBPopupFactory.getInstance().createPopupChooserBuilder(items)
        .setTitle(title)
        .setRenderer(captureRenderer(presentation))
        .setNamerForFiltering { presentation(it).toString() }
        .setItemChosenCallback { choose(it) }
        .createPopup()
