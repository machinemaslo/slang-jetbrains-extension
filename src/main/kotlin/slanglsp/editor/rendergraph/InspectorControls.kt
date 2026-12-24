package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JComponent
import javax.swing.JPanel

internal val inspectorFont get() = JBFont.regular().asPlain()
internal val secondaryFont get() = JBFont.medium().asPlain()

internal fun inspectorCheckBox(label: String, selected: Boolean = false) = JBCheckBox(label, selected).apply {
    font = inspectorFont
}

internal fun inspectorLink(label: String, tooltip: String? = null, navigate: () -> Unit) =
    ActionLink(label) { navigate() }.apply {
        font = inspectorFont
        if (tooltip != null) setToolTipText(HtmlChunk.text(tooltip))
        accessibleContext.accessibleName = label
    }

internal class SelectionRow(gap: Int = 0, private val inset: Int = 0) : JPanel(BorderLayout(JBUI.scale(gap), 0)) {
    var selected = false

    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (!selected) return
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.color = background
            val arc = JBUI.scale(8)
            val left = JBUI.scale(inset)
            graphics.fillRoundRect(left, 0, width - 2 * left, height, arc, arc)
        } finally {
            graphics.dispose()
        }
    }
}

internal fun connectionLink(label: String, tooltip: String, selected: Boolean, navigate: () -> Unit): JComponent {
    val link = inspectorLink(label, tooltip, navigate)
    if (!selected) return link
    return SelectionRow().apply {
        this.selected = true
        background = selectionSurface
        border = JBUI.Borders.empty(2, 6)
        add(link, BorderLayout.CENTER)
    }
}

internal fun inspectorHeading(title: String) = JBLabel(title).apply {
    font = JBFont.regular().headingFont()
}

internal fun inspectorScroll(content: JComponent? = null) = JBScrollPane().apply {
    border = JBUI.Borders.empty()
    if (content != null) setViewportView(content)
}

internal fun explanation(text: String) = JBTextArea(text).apply {
    isEditable = false
    isOpaque = false
    lineWrap = true
    wrapStyleWord = true
    foreground = neutral
    font = inspectorFont
    border = JBUI.Borders.empty()
    accessibleContext.accessibleName = text
}
