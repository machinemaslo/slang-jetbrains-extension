package slanglsp.editor.rendergraph

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.OperationKind

internal fun FrameNode.symbol(): CardSymbol = when (this) {
    is FrameNode.Resource -> when {
        push != null -> CardSymbol.CONSTANT
        description?.kind == "Buffer" -> CardSymbol.BUFFER
        else -> CardSymbol.TEXTURE
    }
    is FrameNode.Pass -> when (kind) {
        OperationKind.DRAW -> CardSymbol.DRAW
        OperationKind.COMPUTE -> CardSymbol.COMPUTE
        OperationKind.RAYS -> CardSymbol.RAYS
        OperationKind.COPY -> CardSymbol.COPY
        OperationKind.CLEAR -> CardSymbol.CLEAR
        OperationKind.RESOLVE -> CardSymbol.RESOLVE
        OperationKind.OTHER -> CardSymbol.OTHER
    }
}

// Draw in a 16-unit vector grid so the same symbols stay sharp at fractional graph zoom.
internal enum class CardSymbol(light: Int, dark: Int) : Icon {
    DRAW(0x235DB6, 0xA7C5FF),
    COMPUTE(0x7042AB, 0xD6B9FF),
    RAYS(0x923F69, 0xFFB3D5),
    COPY(0x5F6269, 0x9FA2A8),
    RESOLVE(0x5F6269, 0x9FA2A8),
    CLEAR(0x5F6269, 0x9FA2A8),
    OTHER(0x5F6269, 0x9FA2A8),
    TEXTURE(0x007564, 0x54C7AB),
    BUFFER(0x286B80, 0x7EB9CE),
    CONSTANT(0x995000, 0xF4AF62);

    val accent = JBColor.namedColor("Slang.RenderGraph.$name", JBColor(light, dark))

    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = iconWidth

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val surface = c?.background ?: JBColor.PanelBackground
        paint(g as Graphics2D, x.toDouble(), y.toDouble(), iconWidth.toDouble(), surface)
    }

    fun paint(canvas: Graphics2D, x: Double, y: Double, size: Double, surface: Color) {
        val g = canvas.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.translate(x, y)
            g.scale(size / 16, size / 16)
            g.color = accent.readableOn(surface, JBColor.foreground(), 3.0)
            g.stroke = symbolStroke
            when (this) {
                DRAW -> {
                    g.draw(triangle)
                    g.fillOval(6, 1, 4, 4)
                    g.fillOval(1, 11, 4, 4)
                    g.fillOval(11, 11, 4, 4)
                }
                COMPUTE -> g.fill(grid)
                RAYS -> {
                    g.drawLine(1, 12, 15, 12)
                    g.drawLine(2, 3, 8, 12)
                    g.drawLine(8, 12, 14, 3)
                    g.drawLine(14, 3, 10, 4)
                    g.drawLine(14, 3, 14, 7)
                    g.fillOval(6, 10, 4, 4)
                }
                COPY -> {
                    g.drawRoundRect(6, 6, 8, 8, 2, 2)
                    g.drawLine(2, 2, 10, 2)
                    g.drawLine(2, 2, 2, 10)
                    g.drawLine(10, 2, 10, 4)
                    g.drawLine(2, 10, 4, 10)
                }
                RESOLVE -> {
                    for (i in 0..2) {
                        g.fillOval(1, 1 + i * 5, 3, 3)
                        g.drawLine(5, 3 + i * 5, 10, 8)
                    }
                    g.fillOval(10, 6, 4, 4)
                }
                CLEAR -> {
                    g.draw(eraser)
                    g.drawLine(5, 7, 10, 12)
                    g.drawLine(6, 14, 15, 14)
                }
                TEXTURE -> {
                    g.drawRoundRect(2, 2, 12, 12, 4, 4)
                    g.fillOval(4, 4, 3, 3)
                    g.drawLine(4, 13, 10, 7)
                    g.drawLine(10, 7, 14, 11)
                }
                BUFFER -> {
                    g.drawRoundRect(2, 2, 12, 12, 3, 3)
                    g.drawLine(2, 6, 14, 6)
                    g.drawLine(2, 10, 14, 10)
                }
                CONSTANT -> {
                    g.drawLine(1, 8, 8, 1)
                    g.drawLine(8, 1, 15, 8)
                    g.drawLine(15, 8, 8, 15)
                    g.drawLine(8, 15, 1, 8)
                    g.fillRect(6, 6, 4, 4)
                }
                OTHER -> g.draw(triangle)
            }
        } finally {
            g.dispose()
        }
    }
}

private val symbolStroke = BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
private val grid = Path2D.Double().apply {
    for (row in 0..2) {
        for (col in 0..2) {
            append(RoundRectangle2D.Double(1.5 + col * 5, 1.5 + row * 5, 3.0, 3.0, 1.5, 1.5), false)
        }
    }
}
private val triangle = Path2D.Double().apply {
    moveTo(8.0, 3.0)
    lineTo(3.0, 13.0)
    lineTo(13.0, 13.0)
    closePath()
}
private val eraser = Path2D.Double().apply {
    moveTo(2.0, 10.0)
    lineTo(10.0, 2.0)
    lineTo(15.0, 7.0)
    lineTo(8.0, 14.0)
    lineTo(6.0, 14.0)
    closePath()
}

internal fun Icon.paintInGraph(canvas: Graphics2D, x: Int, y: Int, size: Int) {
    // Platform icons already include UI scale. The canvas transform applies it along with zoom.
    val g = canvas.create() as Graphics2D
    try {
        val factor = size.toDouble() / maxOf(iconWidth, iconHeight)
        g.translate(x + (size - iconWidth * factor) / 2, y + (size - iconHeight * factor) / 2)
        g.scale(factor, factor)
        paintIcon(null, g, 0, 0)
    } finally {
        g.dispose()
    }
}
