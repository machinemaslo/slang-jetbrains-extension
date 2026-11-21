package slanglsp.editor.navigation.cpp

import com.intellij.openapi.editor.Editor
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridBagLayout
import java.awt.Point
import javax.swing.BoxLayout
import javax.swing.JLayeredPane
import javax.swing.SwingUtilities

/** Gives the native action a showing owner without selecting the background editor's tab. */
internal fun hostPopupEditor(editor: Editor, pane: JLayeredPane, screenPosition: Point): (() -> Unit)? {
    if (editor.contentComponent.isShowing) {
        return {}
    }

    val component = editor.component
    val originalParent = component.parent
    val originalIndex = originalParent?.getComponentZOrder(component) ?: -1
    val constraints = when (val layout = originalParent?.layout) {
        is BorderLayout -> layout.getConstraints(component)
        is GridBagLayout -> layout.getConstraints(component)
        null, is FlowLayout, is BoxLayout -> null
        else -> return null
    }
    val position = Point(screenPosition)
    SwingUtilities.convertPointFromScreen(position, pane)
    pane.add(component, Integer.valueOf(JLayeredPane.FRAME_CONTENT_LAYER - 1))
    component.setBounds(position.x, position.y, 1, 1)
    component.doLayout()

    return restore@{
        if (component.parent !== pane) {
            return@restore
        }
        pane.remove(component)
        if (!editor.isDisposed && originalParent != null) {
            originalParent.add(component, constraints, originalIndex.coerceAtMost(originalParent.componentCount))
            originalParent.revalidate()
            originalParent.repaint()
        }
    }
}
