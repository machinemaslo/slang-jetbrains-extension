package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message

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
            g.color = linkColor
            g.drawLine(0, baseline + 1, minOf(width, metrics.stringWidth(line.text)), baseline + 1)
        }
    } finally {
        g.dispose()
    }
}

internal fun valueSwatch(color: java.awt.Color, value: String) = object : JPanel() {
    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val side = minOf(width, height, JBUI.scale(12))
        val top = minOf(JBUI.scale(2), height - side)
        val arc = JBUI.scale(6)
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.color = color
            graphics.fillRoundRect(0, top, side, side, arc, arc)
            graphics.color = JBColor.border()
            graphics.drawRoundRect(0, top, side - 1, side - 1, arc, arc)
        } finally {
            graphics.dispose()
        }
    }
}.apply {
    preferredSize = JBUI.size(12, 12)
    isOpaque = false
    accessibleContext.accessibleName = value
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
        if (swatch != null) add(valueSwatch(swatch, value), BorderLayout.WEST)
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
