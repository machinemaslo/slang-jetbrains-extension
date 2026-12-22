package slanglsp.editor.rendergraph

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon

/** Vector badges share one grid across the zoomable graph, legend and inspector. */
internal enum class ReviewCategory(val key: String, private val tint: JBColor) : Icon {
    CORRECTNESS("graph.correctness", JBColor.namedColor("Component.errorFocusColor", JBColor(0xBE333A, 0xFF8080))),
    SHADER("graph.shaderChange", CardSymbol.COMPUTE.accent),
    REDUNDANCY("graph.redundancy", CardSymbol.COPY.accent),
    USAGE("graph.usage", CardSymbol.TEXTURE.accent),
    STRUCTURE("graph.structure", CardSymbol.DRAW.accent);

    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = iconWidth

    override fun paintIcon(c: Component?, graphics: Graphics, x: Int, y: Int) {
        val g = graphics.create() as Graphics2D
        try {
            g.translate(x, y)
            g.scale(iconWidth / 16.0, iconHeight / 16.0)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.stroke = BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.color = tint
            when (this) {
                CORRECTNESS, STRUCTURE -> {
                    g.fillOval(1, 1, 14, 14)
                    g.color = JBColor.background()
                    if (this == CORRECTNESS) {
                        g.drawLine(8, 4, 8, 9)
                        g.fillOval(7, 11, 2, 2)
                    } else {
                        g.fillOval(7, 3, 2, 2)
                        g.drawLine(8, 7, 8, 12)
                    }
                }
                SHADER -> {
                    g.drawPolyline(intArrayOf(5, 2, 5), intArrayOf(5, 8, 11), 3)
                    g.drawLine(7, 13, 9, 3)
                    g.drawPolyline(intArrayOf(11, 14, 11), intArrayOf(5, 8, 11), 3)
                }
                REDUNDANCY -> CardSymbol.COPY.paint(g, 0.0, 0.0, 16.0)
                USAGE -> {
                    g.drawLine(3, 8, 12, 3)
                    g.drawLine(3, 8, 12, 13)
                    g.fillOval(1, 6, 4, 4)
                    g.fillOval(10, 1, 4, 4)
                    g.fillOval(10, 11, 4, 4)
                }
            }
        } finally {
            g.dispose()
        }
    }
}
