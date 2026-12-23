package slanglsp.editor.rendergraph

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.fieldCenter

private val swatchOutline = BasicStroke(1f)

/** Constants have values immediately. A buffer has a bound range and either a layout or a captured sample. */
internal fun BindingCard.paintFields(
    g: Graphics2D,
    resource: FrameNode.Resource,
    title: String,
    box: Box,
    end: Int,
    colors: CardColors,
    font: Font,
    metadata: Font,
    expanded: Boolean,
    sample: List<BindingValue>,
    marked: Set<Int>,
    highlighted: Set<Int>,
) {
    val left = box.x + 14
    val width = box.width - 28
    val metrics = g.getFontMetrics(metadata)
    val names = g.getFontMetrics(font)
    fun label(
        text: String, baseline: Int, ink: Color, start: Int = 0, space: Int = width,
        face: Font = metadata, right: Boolean = false,
    ) {
        if (text.isEmpty() || space <= 0) return
        g.font = face
        val background = if (baseline - 4 in highlighted) colors.highlight else colors.surface
        g.color = ink.readableOn(background, colors.foreground)
        val clipped = g.clipText(text, space)
        val offset = if (right) space - g.fontMetrics.stringWidth(clipped) else 0
        g.drawString(clipped, left + start + offset, baseline)
    }

    val buffer = resource.push == null
    val rows = if (buffer) sample.ifEmpty { layout } else values
    if (buffer) {
        val summary = values.firstOrNull()?.text
        if (summary != null) label(summary, box.y + 65, colors.secondary)
        val record = sample.firstOrNull()?.record
        val heading = when {
            record != null -> "$title[$record]"
            sample.firstOrNull()?.value != null -> message("graph.constant")
            sample.isNotEmpty() -> message("graph.bytes")
            layout.isNotEmpty() -> message("graph.fields")
            preview != null && preview.length > 0 -> message("graph.boundRange", preview.start, preview.length)
                .takeUnless { summary?.contains(it) == true }.orEmpty()
            else -> message("graph.noPreview")
        }
        val extra = metrics.stringWidth(more).coerceAtMost(width / 2)
        label(heading, box.y + 88, colors.foreground, space = width - extra - 8, face = font)
        label(more, box.y + 88, colors.secondary, width - extra, extra)
    }

    val nameWidth = (rows.maxOfOrNull { names.stringWidth(it.name) } ?: 0).coerceAtMost(width * 2 / 5)
    val valueStart = nameWidth + 16
    for ((i, row) in rows.withIndex()) {
        val center = box.y + resource.fieldCenter(i)
        val baseline = center + 4
        val available = width - if (center in marked) 18 else 0
        val raw = row.value == null && sample.isNotEmpty()
        val trailing = when {
            !buffer && i == rows.lastIndex && more.isNotBlank() -> more
            expanded && row.offset >= 0 -> listOf("+${row.offset}", row.scalar).filter(String::isNotBlank).joinToString(" ")
            raw -> "+${row.offset}"
            row.value == null -> row.scalar
            else -> ""
        }
        val swatch = if (row.color == null) 0 else 18
        val value = row.value
        val needed = if (value == null) metrics.stringWidth(row.name) else valueStart + swatch + names.stringWidth(value)
        val tail = metrics.stringWidth(trailing).takeIf { it + needed + 8 <= available } ?: 0
        val space = available - if (tail == 0) 0 else tail + 8
        label(trailing, baseline, colors.secondary, available - tail, tail)
        if (value == null) {
            label(row.name, baseline, if (raw) colors.foreground else colors.secondary, space = space)
            continue
        }
        label(row.name, baseline, colors.secondary, space = nameWidth, face = font)
        val start = maxOf(valueStart, space - names.stringWidth(value) - swatch)
        if (row.color != null) {
            g.color = row.color
            g.fillRoundRect(left + start, center - 6, 12, 12, 6, 6)
            g.color = colors.swatchBorder
            g.stroke = swatchOutline
            g.drawRoundRect(left + start, center - 6, 12, 12, 6, 6)
        }
        label(value, baseline, colors.foreground, start + swatch, space - start - swatch, font)
    }
    val sizeWidth = metrics.stringWidth(size).coerceAtMost(width / 2)
    label(size, end - 10, colors.secondary, space = sizeWidth)
    val available = width - sizeWidth - 10
    val address = when {
        buffer && !resource.external -> location
        metrics.stringWidth(footer) <= available -> footer
        else -> location.ifBlank { version }
    }
    label(address, end - 10, colors.secondary, sizeWidth + 10, available, right = true)
}
