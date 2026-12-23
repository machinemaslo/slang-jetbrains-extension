package slanglsp.editor.rendergraph

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon

/** Vector badges share one grid across the zoomable graph, legend and inspector. */
internal enum class ReviewCategory(val key: String, private val tint: JBColor) : Icon {
    CORRECTNESS("graph.correctness", JBColor.namedColor("Label.errorForeground", JBColor(0xC54E58, 0xF57E84))),
    SHADER("graph.shaderChange", JBColor.namedColor("Tree.modifiedItemForeground", linkColor)),
    REDUNDANCY("graph.redundancy", JBColor.namedColor("Label.warningForeground", JBColor(0xA56906, 0xD59637))),
    USAGE("graph.usage", neutral),
    STRUCTURE("graph.structure", neutral);

    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = iconWidth

    override fun paintIcon(c: Component?, graphics: Graphics, x: Int, y: Int) {
        paint(graphics, x, y, iconWidth, c?.background ?: JBColor.PanelBackground)
    }

    fun paint(graphics: Graphics, x: Int, y: Int, size: Int, surface: Color) {
        val g = graphics.create() as Graphics2D
        try {
            g.translate(x, y)
            g.scale(size / 16.0, size / 16.0)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.stroke = BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.color = tint.readableOn(surface, JBColor.foreground(), 3.0)
            when (this) {
                CORRECTNESS, STRUCTURE -> {
                    g.fillOval(1, 1, 14, 14)
                    g.color = surface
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
                REDUNDANCY -> {
                    g.drawPolygon(intArrayOf(8, 15, 1), intArrayOf(1, 14, 14), 3)
                    g.drawLine(8, 6, 8, 9)
                    g.fillOval(7, 11, 2, 2)
                }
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
