package slanglsp.editor.rendergraph

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import kotlin.math.roundToInt
import slanglsp.gpu.graph.Box

/** Work in logical screen pixels. Changing zoom changes the space available, not the UI font. */
internal fun Graphics2D.compactCard(
    box: Box,
    zoom: Double,
    symbol: CardSymbol,
    title: String,
    subtitle: String,
    event: String?,
    image: BufferedImage?,
    foreground: Color,
    secondary: Color,
    binding: Boolean = false,
) {
    val g = create() as Graphics2D
    try {
        g.translate(box.x, box.y)
        g.scale(1 / zoom, 1 / zoom)
        val w = (box.width * zoom).roundToInt()
        val h = (box.height * zoom).roundToInt()
        val shortest = minOf(w, h)
        if (shortest < 4) return
        val pad = (shortest / 10).coerceIn(2, 8)
        val available = w - 2 * pad
        val body = g.font
        val heading = body.deriveFont(Font.BOLD, body.size2D + if (w >= 145 && h >= 72) 2f else 0f)
        val small = body.deriveFont(body.size2D - 1f)
        val line = g.getFontMetrics(heading)
        val meta = g.getFontMetrics(small)
        fun centered(value: String, font: Font, top: Int, color: Color) {
            g.font = font
            g.color = color
            val clipped = g.clipText(value, available)
            g.drawString(clipped, (w - g.fontMetrics.stringWidth(clipped)) / 2, top + g.fontMetrics.ascent)
        }

        if (image != null) {
            val named = h >= 80 && available >= line.stringWidth("MMMMMM")
            val footer = if (named) line.height + 4 else 0
            g.fitImage(image, pad, pad, available, h - 2 * pad - footer)
            if (named) centered(title, heading, h - pad - line.height, foreground)
            return
        }

        val gap = 4
        if (binding && h >= line.height + 2 && line.stringWidth(title) <= available) {
            val showSize = h >= line.height + meta.height + 2 * pad && meta.stringWidth(subtitle) <= available
            val textWidth = maxOf(line.stringWidth(title), if (showSize) meta.stringWidth(subtitle) else 0)
            val size = minOf(22, h - 2 * pad, available - textWidth - 6)
            val iconWidth = if (size >= 14) size + 6 else 0
            val left = (w - textWidth - iconWidth) / 2
            if (iconWidth > 0) symbol.paint(g, left.toDouble(), (h - size) / 2.0, size.toDouble())
            val top = (h - line.height - if (showSize) meta.height else 0) / 2
            g.font = heading
            g.color = foreground
            g.drawString(title, left + iconWidth, top + line.ascent)
            if (showSize) {
                g.font = small
                g.color = secondary
                g.drawString(subtitle, left + iconWidth, top + line.height + meta.ascent)
            }
            return
        }
        val twoLines = h >= 2 * pad + line.height + meta.height + gap + 20 &&
            subtitle.isNotBlank() && subtitle != title && meta.stringWidth(subtitle) <= available
        val label = if (!twoLines && event != null) "$title $event" else title
        val labelWidth = line.stringWidth(label)
        val labelHeight = line.height + if (twoLines) meta.height else 0
        val room = h - 2 * pad
        val stackedSize = minOf(36, available, room - labelHeight - gap)
        if (stackedSize >= 18 && available >= minOf(labelWidth, line.stringWidth("MMMMMM"))) {
            val size = minOf(stackedSize, maxOf(24, h / 3))
            val top = (h - size - gap - labelHeight) / 2
            symbol.paint(g, (w - size) / 2.0, top.toDouble(), size.toDouble())
            centered(label, heading, top + size + gap, foreground)
            if (twoLines) centered(subtitle, small, top + size + gap + line.height, secondary)
            return
        }

        // Short resources and passes can fit one readable row before falling back to a glyph.
        val size = minOf(22, room)
        if (size >= 14 && room >= line.height && labelWidth + size + 6 <= available) {
            val left = (w - labelWidth - size - 6) / 2
            symbol.paint(g, left.toDouble(), (h - size) / 2.0, size.toDouble())
            g.font = heading
            g.color = foreground
            g.drawString(label, left + size + 6, (h - line.height) / 2 + line.ascent)
        } else {
            val icon = minOf(36, shortest - 2 * pad).toDouble()
            symbol.paint(g, (w - icon) / 2, (h - icon) / 2, icon)
        }
    } finally {
        g.dispose()
    }
}
