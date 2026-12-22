package slanglsp.editor.rendergraph

import com.intellij.ui.JBColor
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.geom.Path2D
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
internal enum class CardSymbol(light: Int, dark: Int) {
    DRAW(0x235DB6, 0x80ADFF),
    COMPUTE(0x7042AB, 0xC19BFF),
    RAYS(0x9E356F, 0xF394C5),
    COPY(0x995000, 0xF4AF62),
    RESOLVE(0x995000, 0xF4AF62),
    CLEAR(0x826000, 0xE9CD72),
    OTHER(0x555E6B, 0xB6BFCE),
    TEXTURE(0x007564, 0x54C7AB),
    BUFFER(0x086984, 0x64C6E1),
    CONSTANT(0x995000, 0xF4AF62);

    val accent = JBColor.namedColor("Slang.RenderGraph.$name", JBColor(light, dark))

    fun paint(canvas: Graphics2D, x: Double, y: Double, size: Double, color: Color = accent) {
        val g = canvas.create() as Graphics2D
        try {
            g.translate(x, y)
            g.scale(size / 16, size / 16)
            g.color = color
            g.stroke = symbolStroke
            when (this) {
                DRAW -> {
                    g.draw(triangle)
                    g.fillOval(6, 1, 4, 4)
                    g.fillOval(0, 11, 4, 4)
                    g.fillOval(12, 11, 4, 4)
                }
                COMPUTE -> {
                    for (row in 0..2) for (col in 0..2) {
                        g.fillRoundRect(1 + col * 5, 1 + row * 5, 4, 4, 1, 1)
                    }
                }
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
                    g.drawRoundRect(1, 2, 14, 12, 3, 3)
                    g.fillOval(4, 4, 3, 3)
                    g.drawLine(4, 13, 10, 7)
                    g.drawLine(10, 7, 15, 12)
                }
                BUFFER -> for (i in 0..2) {
                    g.drawRoundRect(2, 1 + i * 5, 12, 3, 1, 1)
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

private val symbolStroke = BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
private val triangle = Path2D.Double().apply {
    moveTo(8.0, 3.0)
    lineTo(2.0, 13.0)
    lineTo(14.0, 13.0)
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
