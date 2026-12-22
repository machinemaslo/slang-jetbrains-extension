package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message

/** Keep replay components mounted only while visible. Secondary tools return to the same selection. */
internal class InspectorViews : JPanel(BorderLayout()) {
    private val choices = linkedMapOf<String, Lazy<JComponent>>()
    private var primary = ""
    private val actions = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(12), JBUI.scale(4)))

    init {
        getAccessibleContext().accessibleName = message("graph.details")
    }

    fun reset() {
        removeAll()
        choices.clear()
    }

    fun addView(title: String, panel: JComponent) {
        choices[title] = lazyOf(panel)
    }

    fun addView(title: String, create: () -> JComponent) {
        choices[title] = lazy(create)
    }

    fun present(preferred: String? = null) {
        primary = preferred?.takeIf { it in choices } ?: choices.keys.first()
        display(primary)
    }

    fun display(title: String) {
        val panel = choices[title]?.value ?: return
        removeAll()
        actions.removeAll()
        add(panel)
        if (title != primary) {
            actions.add(ActionLink(message("graph.backSelection")) { display(primary) })
        } else {
            for (key in choices.keys) {
                if (key == primary || key == message("graph.pipeline") || key == message("graph.bindings")) continue
                actions.add(ActionLink(key) { display(key) })
            }
        }
        if (actions.componentCount > 0) add(actions, BorderLayout.SOUTH)
        revalidate()
        repaint()
    }
}

internal fun inspectorLink(label: String, tooltip: String, navigate: () -> Unit) =
    ActionLink(label) { navigate() }.apply {
        setToolTipText(HtmlChunk.text(tooltip))
        accessibleContext.accessibleName = label
    }

internal fun inspectorHeading(title: String) = JBLabel(title).apply {
    font = JBFont.regular().asBold()
}

internal fun explanation(text: String) = JBTextArea(text).apply {
    isEditable = false
    isOpaque = false
    lineWrap = true
    wrapStyleWord = true
    foreground = neutral
    font = JBFont.regular()
    border = JBUI.Borders.empty()
    accessibleContext.accessibleName = text
}

internal fun fieldColor(name: String, value: String): JBColor? {
    if (listOf("color", "colour", "tint", "albedo").none { name.contains(it, ignoreCase = true) }) return null
    val channels = value.substringAfterLast('→').split(',').map { it.trim().toFloatOrNull() ?: return null }
    if (channels.size !in 3..4 || channels.any { it !in 0f..1f }) return null
    val rgb = channels.take(3).fold(0) { color, channel -> (color shl 8) or (channel * 255).roundToInt() }
    return JBColor(rgb, rgb)
}

internal fun declarationLabel(line: CodeLine, open: (SourceJump) -> Unit): JComponent {
    val jump = line.jump
    val component = if (jump == null) {
        object : JBLabel(line.text) {
            override fun paintComponent(g: Graphics) {
                paintCode(g, line, false)
            }
        }
    } else {
        object : ActionLink(line.text, { open(jump) }) {
            override fun paintComponent(g: Graphics) {
                paintCode(g, line, model.isRollover || hasFocus())
            }
        }.apply {
            isRolloverEnabled = true
            horizontalAlignment = SwingConstants.LEFT
        }
    }
    return component.apply {
        font = graphCodeFont(JBFont.regular().size2D)
        setToolTipText(HtmlChunk.text(listOfNotNull(line.text, jump?.path).joinToString(" · ")))
        accessibleContext.accessibleName = line.text
    }
}

private fun JComponent.paintCode(graphics: Graphics, line: CodeLine, underline: Boolean) {
    val g = graphics.create() as Graphics2D
    try {
        g.font = font
        val metrics = g.fontMetrics
        val baseline = (height + metrics.ascent - metrics.descent) / 2
        line.paint(g, 0, baseline, width, JBColor.foreground(), parent?.background ?: background, false)
        if (underline) {
            g.color = focusColor
            g.drawLine(0, baseline + 1, minOf(width, metrics.stringWidth(line.text)), baseline + 1)
        }
    } finally {
        g.dispose()
    }
}

internal fun fieldValue(
    declaration: CodeLine?, name: String, type: String, value: String, offset: Int, open: (SourceJump) -> Unit,
): JComponent {
    val line = declaration ?: CodeLine("$type $name · ${message("graph.reflected")}")
    val swatch = fieldColor(name, value)
    val data = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        add(explanation(value).apply {
            foreground = JBColor.foreground()
            font = graphCodeFont(JBFont.regular().size2D)
            accessibleContext.accessibleName = "$name = $value"
        })
        if (swatch != null) add(object : JPanel() {
            override fun paintComponent(g: Graphics) {
                super.paintComponent(g)
                val side = minOf(width, height)
                g.color = swatch
                g.fillRect(0, JBUI.scale(2), side, side)
                g.color = JBColor.border()
                g.drawRect(0, JBUI.scale(2), side - 1, side - 1)
            }
        }.apply {
            preferredSize = JBUI.size(12, 12)
            isOpaque = false
            accessibleContext.accessibleName = value
        }, BorderLayout.WEST)
    }
    return JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        add(JBLabel(if (offset >= 0) "+$offset" else "", SwingConstants.RIGHT).apply {
            foreground = neutral
            font = graphCodeFont(JBFont.medium().size2D)
            verticalAlignment = SwingConstants.TOP
            preferredSize = Dimension(getFontMetrics(font).stringWidth("+65535"), preferredSize.height)
        }, BorderLayout.WEST)
        add(JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            add(declarationLabel(line, open), BorderLayout.NORTH)
            add(data)
        })
    }
}

internal fun inspectorProperty(label: String, value: String, navigate: (() -> Unit)? = null): JComponent {
    val caption = if (navigate == null) JBLabel(label).apply { foreground = neutral }
    else inspectorLink(label, label, navigate)
    return JPanel(BorderLayout(0, JBUI.scale(2))).apply {
        add(caption, BorderLayout.NORTH)
        add(JBTextArea(value).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            font = graphCodeFont(JBFont.regular().size2D)
            border = JBUI.Borders.empty()
            accessibleContext.accessibleName = label
            setToolTipText(HtmlChunk.text(value))
        })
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

internal fun inspectorSection(title: String, expanded: MutableSet<String>, create: () -> JComponent): JComponent {
    val section = JPanel(BorderLayout(0, JBUI.scale(6)))
    val content by lazy(create)
    val toggle = ActionLink(title).apply {
        font = JBFont.regular().asBold()
        icon = disclosureIcon(title in expanded)
    }
    toggle.addActionListener {
        if (expanded.remove(title)) {
            section.remove(content)
        } else {
            expanded.add(title)
            section.add(content, BorderLayout.CENTER)
        }
        toggle.icon = disclosureIcon(title in expanded)
        section.revalidate()
        section.repaint()
    }
    section.add(toggle, BorderLayout.NORTH)
    if (title in expanded) section.add(content, BorderLayout.CENTER)
    return section
}
