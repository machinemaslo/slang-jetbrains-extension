package slanglsp.editor.rendergraph

import java.awt.Color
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
    colors: CardColors,
    detail: Detail,
    fonts: GraphFonts,
    header: Color,
) {
    val g = create() as Graphics2D
    try {
        g.translate(box.x, box.y)
        g.scale(1 / zoom, 1 / zoom)
        val w = (box.width * zoom).roundToInt()
        val h = (box.height * zoom).roundToInt()
        val shortest = minOf(w, h)
        if (shortest < 4) return
        val overview = detail == Detail.OVERVIEW
        val pad = (shortest / 10).coerceIn(2, if (overview) 4 else 8)
        val available = w - 2 * pad
        val foreground = if (header === colors.surface) colors.foreground else colors.foreground.readableOn(header, colors.foreground, 7.0)
        val secondary = colors.secondary.readableOn(header, foreground)
        val heading = when {
            overview -> fonts.small
            event != null -> fonts.title
            else -> fonts.regular
        }
        val small = fonts.small
        val line = g.getFontMetrics(heading)
        val meta = g.getFontMetrics(small)
        if (image != null) {
            val named = !overview && h - pad * 2 >= line.height + 40
            val footer = if (named) line.height + 5 else 0
            g.fitImage(image, pad, pad, available, h - 2 * pad - footer, cardSurface = colors.surface)
            if (named) {
                g.font = heading
                val captionWidth = w - 10
                val suffix = event?.takeIf { line.stringWidth(title) + 8 + meta.stringWidth(it) <= captionWidth }
                val label = g.clipText(title, captionWidth)
                val length = line.stringWidth(label)
                val left = (w - length - if (suffix == null) 0 else meta.stringWidth(suffix) + 8) / 2
                val baseline = h - pad - line.descent
                g.color = foreground
                g.drawString(label, left, baseline)
                if (suffix != null) {
                    g.font = small
                    g.color = secondary
                    g.drawString(suffix, left + length + 8, baseline)
                }
            }
            return
        }

        val room = h - 2 * pad
        val gap = if (overview || w < 100) 4 else 8
        val size = minOf(if (overview || w < 100) 16 else if (event != null) 24 else 18, room, available)
        val space = available - size - gap
        val twoLines = !overview && room >= line.height + meta.height + 2
        val sub = if (twoLines && subtitle != title) {
            subtitle.takeIf { meta.stringWidth(it) <= space } ?: event.orEmpty()
        } else ""
        val label = when {
            event == null || sub.isNotEmpty() -> title
            line.stringWidth("$title $event") <= space -> "$title $event"
            !overview && line.stringWidth(title) <= space -> title
            else -> event
        }
        g.font = heading
        val clipped = if (space >= line.stringWidth(label) || space >= line.stringWidth("MM...")) {
            g.clipText(label, space)
        } else ""
        if (clipped.isEmpty() || room < line.height || meta.stringWidth(sub) > space) {
            symbol.paint(g, (w - size) / 2.0, (h - size) / 2.0, size.toDouble(), header)
            return
        }
        val textWidth = maxOf(line.stringWidth(clipped), meta.stringWidth(sub))
        val left = (w - textWidth - size - gap) / 2
        val top = (h - line.height - if (sub.isEmpty()) 0 else meta.height + 2) / 2
        symbol.paint(g, left.toDouble(), (h - size) / 2.0, size.toDouble(), header)
        g.color = foreground
        g.drawString(clipped, left + size + gap, top + line.ascent)
        if (sub.isNotEmpty()) {
            g.font = small
            g.color = secondary
            g.drawString(sub, left + size + gap, top + line.height + 2 + meta.ascent)
        }
    } finally {
        g.dispose()
    }
}
