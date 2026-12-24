package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable

private fun inspectorValue(label: String, value: String) = explanation(value).apply {
    foreground = JBColor.foreground()
    font = graphCodeFont(JBFont.regular().size2D)
    accessibleContext.accessibleName = label
    setToolTipText(HtmlChunk.text(value))
}

internal fun inspectorMetrics(rows: List<Pair<String, String>>) = JPanel(GridBagLayout()).apply {
    for ((label, value) in rows) {
        add(inspectorCaption(label), GridBagConstraints().apply {
            anchor = GridBagConstraints.FIRST_LINE_START
            insets = JBUI.insets(2, 0, 2, 12)
        })
        add(inspectorValue(label, value), GridBagConstraints().apply {
            gridwidth = GridBagConstraints.REMAINDER
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(2, 0)
        })
    }
}

internal fun inspectorNote(title: String, text: String) = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
    add(inspectorHeading(title), BorderLayout.NORTH)
    add(explanation(text))
}

private fun inspectorCaption(text: String) = JBLabel(text).apply {
    font = inspectorFont
    foreground = neutral
}

internal fun inspectorProperty(label: String, value: String, navigate: (() -> Unit)? = null): JComponent {
    val caption = if (navigate == null) inspectorCaption(label)
    else inspectorLink(label, label, navigate)
    return JPanel(BorderLayout(0, JBUI.scale(2))).apply {
        add(caption, BorderLayout.NORTH)
        add(inspectorValue(label, value))
    }
}

private class PropertiesPanel : JPanel(VerticalLayout(JBUI.scale(8))), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getScrollableUnitIncrement(rect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(rect: Rectangle, orientation: Int, direction: Int) = rect.height
}

internal fun inspectorProperties(build: JPanel.() -> Unit): JPanel = PropertiesPanel().apply(build)

internal fun inspectorSection(
    title: String, expanded: MutableSet<String>, key: String = title, create: () -> JComponent,
): JComponent {
    val section = JPanel(BorderLayout(0, JBUI.scale(6)))
    val content by lazy(create)
    val toggle = ActionLink(title).apply {
        font = inspectorFont
        icon = disclosureIcon(key in expanded)
    }
    toggle.addActionListener {
        if (expanded.remove(key)) {
            section.remove(content)
        } else {
            expanded.add(key)
            section.add(content, BorderLayout.CENTER)
        }
        toggle.icon = disclosureIcon(key in expanded)
        section.revalidate()
        section.repaint()
    }
    section.add(toggle, BorderLayout.NORTH)
    if (key in expanded) section.add(content, BorderLayout.CENTER)
    return section
}
