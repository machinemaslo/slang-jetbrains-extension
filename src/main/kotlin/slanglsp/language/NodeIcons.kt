package slanglsp.language

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon

internal object NodeIcons {
    val entryPoint = IconLoader.getIcon("/icons/entryPoint.svg", NodeIcons::class.java)
    val struct = IconLoader.getIcon("/icons/struct.svg", NodeIcons::class.java)

    val entryPointFile = IconLoader.getIcon("/icons/entryPointFile.svg", NodeIcons::class.java)
    val structFile = IconLoader.getIcon("/icons/structFile.svg", NodeIcons::class.java)
    val interfaceFile = IconLoader.getIcon("/icons/interfaceFile.svg", NodeIcons::class.java)
    val enumFile = IconLoader.getIcon("/icons/enumFile.svg", NodeIcons::class.java)
    val classFile = IconLoader.getIcon("/icons/classFile.svg", NodeIcons::class.java)

    private val stages = mapOf(
        "vertex" to "VS", "fragment" to "PS", "compute" to "CS", "geometry" to "GS",
        "hull" to "HS", "domain" to "DS", "mesh" to "MS", "amplification" to "AS",
        "raygeneration" to "RG", "intersection" to "IS", "anyhit" to "AH", "closesthit" to "CH",
        "miss" to "RM", "callable" to "CB", "dispatch" to "DP", "node" to "NS",
    ).mapValues { StageIcon(it.value) }

    fun stage(names: List<String>): Icon = stages[names.singleOrNull()] ?: entryPoint
}

/** The full stage is also present in the row label, independently of color and font size. */
private class StageIcon(private val abbreviation: String) : Icon {
    override fun getIconWidth(): Int = JBUI.scale(16)
    override fun getIconHeight(): Int = iconWidth

    override fun paintIcon(component: Component?, graphics: Graphics, x: Int, y: Int) {
        val g = graphics.create(x, y, iconWidth, iconHeight) as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val radius = JBUI.scale(5)
            g.color = JBColor(0xE3F5E6, 0x253627)
            g.fillRoundRect(0, 0, iconWidth, iconHeight, radius, radius)
            g.color = JBColor(0x146A2A, 0x94D89A)
            g.font = Font(Font.MONOSPACED, Font.BOLD, JBUI.scale(10))
            val metrics = g.fontMetrics
            val left = (iconWidth - metrics.stringWidth(abbreviation)) / 2
            g.drawString(abbreviation, left, (iconHeight + metrics.ascent - metrics.descent) / 2)
        } finally {
            g.dispose()
        }
    }
}
