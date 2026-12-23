package slanglsp.editor.rendergraph

import com.intellij.ui.ColorUtil
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.MultipleGradientPaint
import java.awt.RadialGradientPaint
import java.awt.geom.Rectangle2D
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.CARD_HEADER
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.STAGE_STEP
import slanglsp.renderdoc.Preview

private fun Box.headerGradient(tint: Color, surface: Color, compact: Boolean, header: Int): RadialGradientPaint {
    val cx = x + width * 0.10
    val cy = y + if (compact) height * 0.5 else 0.0
    val rx = width * 0.90
    val ry = if (compact) height * 0.94 else header + 5.0
    return RadialGradientPaint(
        Rectangle2D.Double(cx - rx, cy - ry, rx * 2, ry * 2),
        floatArrayOf(0f, 0.35f, 0.7f, 1f),
        arrayOf(tint, ColorUtil.mix(tint, surface, 0.15), ColorUtil.mix(tint, surface, 0.65), surface),
        MultipleGradientPaint.CycleMethod.NO_CYCLE,
    )
}

/** The drawing state is local to one visible card. No Swing graphics are retained by a scene. */
internal class CardPainter(
    private val g: Graphics2D,
    private val style: GraphStyle,
    private val card: Card,
    private val colors: CardColors,
    private val selected: Boolean,
    private val highlightedRows: Set<Int>,
    private val selection: GraphSelection,
    private val findings: GraphFindings,
    private val content: GraphContent,
) {
    private val detail get() = style.detail
    private val zoom get() = style.zoom
    private val strokes get() = style.strokes
    private val fonts get() = style.fonts
    private val surface get() = colors.surface
    private val foreground get() = colors.foreground
    private val secondary get() = colors.secondary
    private val regular get() = fonts.regular
    private val small get() = fonts.small
    private val code get() = fonts.code
    private val metadata get() = fonts.metadata
    private val marked = findings.markedRows[card.node.id].orEmpty()
    private val tint = if (card.shaderPass) colors.headerTint(card.symbol, detail) else null
    private val titleLeft = if (card.shaderPass) 48 else 40

    fun paint(bounds: Box, pixel: Pair<Int, Int>?) = with(card) {
        val preview = if (content.thumbnails) resource?.let { content.previews[it.id] } else null
        val compact = detail < Detail.PORTS
        val outline = shapeAt(bounds, zoom)
        g.paint = if (tint == null) surface else bounds.headerGradient(tint, surface, compact, headerHeight)
        g.fill(outline)
        g.color = if (selected || resource?.external == true) colors.border else colors.outline
        g.stroke = when {
            selected -> strokes.selected
            resource?.external == true -> strokes.external
            else -> strokes.outline
        }
        g.draw(outline)
        if (compact) {
            g.compactCard(bounds, zoom, symbol, title, subtitle, if (preview?.image == null) event else compactEvent,
                preview?.image, colors, detail, fonts, tint ?: surface)
            return@with
        }
        val original = g.font
        with(box) {
            // Paint highlights first so they never tint shader text, swatches or preview pixels.
            g.color = colors.highlight
            for (row in highlightedRows) {
                g.fillRoundRect(x + 6, row - 11, width - 12, 22, 10, 10)
            }
        }
        paintHeader()
        when (val item = node) {
            is FrameNode.Resource -> paintResource(item, preview, pixel)
            is FrameNode.Pass -> {
                paintStages(item)
                paintDescriptors()
                paintPorts(item)
            }
        }
        g.font = original
    }

    private fun highlighted(baseline: Int) = highlightedRows.any { baseline - it in -9..9 }

    // Use the peak tint as the contrast bound for every label over the fade.
    private fun rowSurface(baseline: Int) = when {
        highlighted(baseline) -> colors.highlight
        tint != null && baseline <= card.box.y + card.headerHeight + 5 -> tint
        else -> surface
    }

    private fun text(
        value: String,
        baseline: Int,
        font: Font,
        color: Color,
        left: Int = 14,
        limit: Int = card.box.width - 28,
        alignRight: Boolean = false,
        background: Color = rowSurface(baseline),
    ) {
        if (value.isBlank() || limit <= 0) return
        g.font = font
        g.color = if (background === surface) color else color.readableOn(background, foreground)
        val clipped = g.clipText(value, limit)
        val offset = if (alignRight) limit - g.fontMetrics.stringWidth(clipped) else 0
        g.drawString(clipped, card.box.x + left + offset, baseline)
    }

    private fun divider(at: Int) {
        g.color = colors.divider
        g.stroke = strokes.outline
        g.drawLine(card.box.x + 14, at, card.box.right - 14, at)
    }

    private fun paintType(type: CodeLine, baseline: Int, left: Int, available: Int, output: Boolean = false) {
        g.font = metadata
        type.paint(g, card.box.x + left, baseline, available, secondary, rowSurface(baseline), output)
    }

    private fun variable(
        name: String, type: CodeLine?, baseline: Int, left: Int, available: Int,
        output: Boolean = false, column: Int = 0, semantic: String = "",
    ) {
        val metrics = g.getFontMetrics(code)
        val nameWidth = minOf(available, metrics.stringWidth(name))
        val nameLeft = if (output) left + available - nameWidth else left
        text(name, baseline, code, foreground, nameLeft, nameWidth, output)
        if (type == null) return
        val slot = maxOf(nameWidth, column)
        val space = available - slot - 14
        if (space <= 24) return
        val typeLeft = if (output) left else left + slot + 14
        val labels = g.getFontMetrics(metadata)
        val suffix = if (semantic.isEmpty()) "" else " · $semantic"
        val suffixWidth = labels.stringWidth(suffix)
        if (suffixWidth > 0 && labels.stringWidth(type.text) + suffixWidth <= space) {
            text(suffix, baseline, metadata, secondary, typeLeft + space - suffixWidth, suffixWidth)
            paintType(type, baseline, typeLeft, space - suffixWidth, output)
        } else {
            paintType(type, baseline, typeLeft, space, output)
        }
    }

    private fun Card.paintHeader() = with(box) {
        val dispatch = (node as? FrameNode.Pass)?.let { content.dispatches[it.id] }
        val caption = when {
            versionLabel != null -> versionLabel
            binding != null && zoom < 0.9 -> when (resource?.push?.source) {
                "InlineUniform" -> message("graph.inlineShort")
                "PushConstants" -> message("graph.pushShort")
                "RootConstants" -> message("graph.rootShort")
                else -> message("graph.buffer")
            }
            binding != null -> binding.category
            resource != null -> resource.type().takeUnless { it == title }.orEmpty()
            dispatch != null -> listOfNotNull(operation, dispatch).joinToString(" · ")
            else -> operation.orEmpty()
        }
        val titleFont = if (shaderPass) fonts.operation else fonts.title
        if (shaderPass) symbol.paint(g, x + 14.0, y + 10.0, 24.0, tint ?: surface)
        else symbol.paint(g, x + 14.0, y + 8.0, 18.0, surface)
        val eventWidth = event?.let { g.getFontMetrics(metadata).stringWidth(it) + 10 } ?: 0
        val titleY = y + (if (shaderPass) 21 else 17) +
            g.getFontMetrics(titleFont).let { (it.ascent - it.descent) / 2 }
        val captionFont = if (versionLabel != null) metadata else small
        val captionWidth = if (shaderPass) 0 else
            minOf((width / 2 - eventWidth).coerceAtLeast(0), g.getFontMetrics(captionFont).stringWidth(caption))
        val titleInk = if (tint == null) foreground else foreground.readableOn(tint, foreground, 7.0)
        text(title, titleY, titleFont, titleInk, titleLeft, width - titleLeft - 22 - captionWidth - eventWidth)
        if (shaderPass) {
            text(caption, y + 45, small, secondary, titleLeft, width - titleLeft - 14)
        } else {
            text(caption, titleY, captionFont, secondary, width - 14 - captionWidth - eventWidth, captionWidth, true)
        }
        if (event != null) {
            text(event, titleY, metadata, secondary, width - 14 - eventWidth, eventWidth, true, surface)
        }
    }

    private fun Card.paintResource(node: FrameNode.Resource, preview: Preview?, pixel: Pair<Int, Int>?) = with(box) {
        val end = bottom - historyHeight
        if (historyHeight > 0) {
            divider(end)
            val baseline = bottom - 7
            if (previous != null) text("‹ #${previous.event}", baseline, metadata, colors.link, limit = width / 3 - 12)
            if (next != null) text("#${next.event} ›", baseline, metadata, colors.link,
                left = width * 2 / 3, limit = width / 3 - 12, alignRight = true)
            val label = message("graph.writes")
            val size = minOf(g.getFontMetrics(small).stringWidth(label), width / 3)
            text(label, baseline, small, secondary, (width - size) / 2, size)
        }
        if (binding != null) {
            paintType(binding.type, typeCenter + 4, 14, width - 28)
            binding.paintFields(g, node, title, box, end, colors, code, metadata,
                detail == Detail.EXPANDED, content.samples[node.id].orEmpty(), marked, highlightedRows)
        } else {
            paintTexture(node, preview, pixel, end)
        }
    }

    private fun Card.paintTexture(node: FrameNode.Resource, preview: Preview?, pixel: Pair<Int, Int>?, end: Int) = with(box) {
        val data = node.description
        val outlineArea = selection.selected != null && selection.selected == writtenBy
        val image = preview?.image
        if (image != null) {
            val mip = node.id.region.mip.toInt()
            val detailLine = sliceLabel ?: if (node.external) message("graph.external") else null
            val extraHeight = if (detailLine == null) 0 else 21
            g.fitImage(image, x + 14, y + CARD_HEADER + 4, width - 28, height - historyHeight - CARD_HEADER - 34 - extraHeight,
                area.takeIf { selected || outlineArea }, maxOf(1L, (data?.width ?: 0L) shr mip),
                maxOf(1L, (data?.height ?: 0L) shr mip), pixel, surface)
            val size = minOf(width / 2, g.getFontMetrics(metadata).stringWidth(dimensions))
            text(dimensions, end - 10 - extraHeight, metadata, secondary, limit = size)
            text(format, end - 10 - extraHeight, metadata, secondary,
                24 + size, width - 38 - size, true)
            if (detailLine != null) text(detailLine, end - 10, small, secondary)
        } else {
            val middle = centerY + (CARD_HEADER - historyHeight) / 2
            val rows = if (preview?.failure != null) imageRows + message("graph.noPreview") else imageRows
            val icon = minOf(36, height - CARD_HEADER - rows.size * 18 - 24).coerceAtLeast(0)
            val top = middle - (icon + rows.size * 18) / 2
            if (icon >= 16) symbol.paint(g, x + (width - icon) / 2.0, top.toDouble(), icon.toDouble(), surface)
            rows.forEachIndexed { i, value ->
                val font = if (i < imageRows.size) metadata else small
                val size = minOf(width - 24, g.getFontMetrics(font).stringWidth(value))
                text(value, top + icon + 15 + i * 18, font,
                    if (i == 0) foreground else secondary, (width - size) / 2, size)
            }
        }
    }

    private fun Card.paintStages(node: FrameNode.Pass) = with(box) {
        val changedStages = findings.changedStages[node.id].orEmpty()
        val body = headerHeight - CARD_HEADER
        val middle = y + CARD_HEADER + body / 2
        val limit = width - 28
        val first = y + node.stageCenter(0) + 5
        if (node.stageRows == 0) targetLines.forEachIndexed { i, value ->
            val font = if (g.getFontMetrics(code).stringWidth(value) <= limit) code else metadata
            text(value, middle + 5 + (2 * i - targetLines.lastIndex) * 10, font,
                if (i == 0) foreground else secondary, limit = limit)
        }
        val singleCompute = kind == OperationKind.COMPUTE && visibleStages.size == 1
        val column = if (singleCompute) 0 else visibleStages.maxOfOrNull {
            g.getFontMetrics(small).stringWidth(it.first)
        }?.coerceAtMost(limit / 2) ?: 0
        visibleStages.forEachIndexed { i, (stage, name) ->
            val baseline = first + STAGE_STEP * i
            if (!singleCompute) text(stage, baseline, small, secondary, titleLeft, column)
            val offset = titleLeft + if (singleCompute) 0 else column + 10
            val changed = changedStages[baseline - 5]
            val space = width - 14 - offset - if (baseline - 5 in marked) 20 else 0
            if (changed != null) {
                val status = message("graph.sourceDiffers")
                val statusWidth = minOf(space / 2, g.getFontMetrics(small).stringWidth(status))
                text(changed.ifBlank { name }, baseline, code, foreground, offset, space - statusWidth - 10)
                text(status, baseline, small, colors.link, offset + space - statusWidth, statusWidth, true)
            } else text(name, baseline, code, foreground, offset, space)
        }
        if (extra.isNotEmpty()) {
            val baseline = first + 2 * STAGE_STEP
            val label = if (baseline - 5 in changedStages) "$extra · ${message("graph.sourceDiffers")}" else extra
            text(label, baseline, small, secondary, titleLeft, width - titleLeft - 32)
        }
        for ((i, sampler) in samplers.withIndex()) {
            text(sampler, first + (node.stageRows + i) * STAGE_STEP, metadata, secondary)
        }
    }

    private fun Card.paintDescriptors() = with(box) {
        val activeSet = selection.activeGroup?.takeIf { it.pass == node.id }?.space
        for (section in sections) {
            val group = section.group
            val top = y + group.top
            val active = activeSet == group.space || highlighted(top + 20)
            val header = if (active) colors.highlight else colors.group
            g.color = header
            g.fillRoundRect(x + 8, top, width - 16, DescriptorGroup.HEADER, 8, 8)
            disclosureIcon(group.expanded).paintInGraph(g, x + 12, top + 8, 14)
            val inset = if (top + DescriptorGroup.HEADER / 2 in marked) 18 else 0
            val countWidth = g.getFontMetrics(small).stringWidth(section.count).coerceAtMost(width - 136 - inset)
            text(section.caption, top + 20, regular, foreground, 30, width - countWidth - 54, background = header)
            text(section.count, top + 20, small, secondary, width - 16 - countWidth - inset, countWidth, true, header)
            for ((i, row) in section.rows.withIndex()) {
                val baseline = y + group.rowTop(i) + 17
                val declaration = row.declaration
                if (declaration != null) {
                    val gutter = g.getFontMetrics(code).stringWidth(row.address).coerceAtMost(width / 3)
                    text(row.address, baseline, code, secondary, 30, gutter)
                    val available = width - gutter - if (baseline - 4 in marked) 72 else 54
                    variable(row.label, declaration.type, baseline, 38 + gutter, available)
                    continue
                }
                val status = row.type.ifBlank { row.status }
                val statusWidth = if (detail == Detail.EXPANDED) {
                    g.getFontMetrics(small).stringWidth(status).coerceAtMost(width / 2 - 16)
                } else 0
                val color = if (row.accessed) foreground else secondary
                text(row.name, baseline, code, color, 30, width - statusWidth - 54)
                if (statusWidth > 0) {
                    text(status, baseline, small, secondary, width - 16 - statusWidth, statusWidth, true)
                }
            }
        }
    }

    private fun Card.paintPorts(node: FrameNode.Pass) = with(box) {
        if (inputs.isEmpty() && outputs.isEmpty()) return@with
        if (headerHeight > CARD_HEADER || sections.isNotEmpty()) divider(portY - 17)
        val metrics = g.getFontMetrics(code)
        val both = node.stageRows == 0 && inputs.isNotEmpty() && outputs.isNotEmpty()
        // Transfer rows share a line. Let a long name use space left by a short one.
        val shared = width - 40
        val inputWidth = if (both) {
            val read = inputs.maxOf { metrics.stringWidth(it.name) }
            val write = outputs.maxOf { metrics.stringWidth(it.name) }
            when {
                read > shared / 2 -> minOf(read, maxOf(shared - write, shared / 2))
                write > shared / 2 -> maxOf(read, shared - write)
                else -> shared / 2
            }
        } else width - 28
        fun ports(items: List<Port>, output: Boolean) {
            if (items.isEmpty()) return
            val room = if (both && output) shared - inputWidth else inputWidth
            val nameColumn = if (both) 0 else items.maxOf { metrics.stringWidth(it.name) }.coerceAtMost(width / 3)
            for (port in items) {
                val (link, portY, name, declaration) = port
                val inset = if (portY in marked) 18 else 0
                val limit = room - inset
                val start = if (output) width - limit - 14 else 14
                if (kind == OperationKind.CLEAR && link.access.clearValue.isNotBlank()) {
                    val value = link.access.clearValue
                    val space = minOf(limit * 2 / 3, g.getFontMetrics(code).stringWidth(value))
                    text(name, portY + 4, regular, foreground, start, limit - space - 8)
                    text(value, portY + 4, code, foreground, start + limit - space, space, true)
                } else {
                    variable(name, declaration?.type, portY + 4, start, limit, output, nameColumn, port.semantic)
                }
            }
        }
        ports(inputs, false)
        ports(outputs, true)
    }
}
