package slanglsp.editor.rendergraph

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import slanglsp.SlangBundle.message
import slanglsp.gpu.Confidence
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.CARD_HEADER
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.Route
import slanglsp.gpu.graph.passHeaderHeight
import slanglsp.renderdoc.DescriptorSlot
import slanglsp.renderdoc.Preview
import slanglsp.renderdoc.TransferArea

internal val focusColor = JBColor.namedColor("Component.focusColor", JBColor(0x3574F0, 0x82AEFF))
internal val neutral = JBColor.namedColor("Label.infoForeground", JBColor(0x626975, 0xA7AFBD))
private val border = JBColor.namedColor("Component.borderColor", JBColor.border())
private val separator = JBColor.namedColor("Separator.separatorColor", border)
private val cardOutline = BasicStroke(1f)
internal class GraphStrokes(zoom: Double) {
    private val unit = (1 / zoom).toFloat()
    val outline = BasicStroke(unit)
    val selected = BasicStroke(2.5f * unit)
    val external = BasicStroke(unit, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(5 * unit, 4 * unit), 0f)
    val preserved = BasicStroke(1.6f * unit, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(10 * unit, 3 * unit, 2 * unit, 3 * unit), 0f)
    val port = BasicStroke(1.5f * unit)
    val normal = EdgeStrokes(1.4f * unit, unit)
    val active = EdgeStrokes(2.4f * unit, unit)
}

internal fun DescriptorSlot.stateLabel() = when (status) {
    "accessed" -> message("graph.accessed")
    "setBound" -> message("graph.setBound")
    "tableBound" -> message("graph.tableBound")
    "boundDescriptor" -> message("graph.descriptorBound")
    "declared" -> message("graph.declared")
    "unbound" -> message("graph.unbound")
    else -> message("graph.unknownBinding")
}

internal fun DescriptorSlot.typeLabel() = when {
    sampler.isNotBlank() -> "$kind · $sampler"
    kind.startsWith("INLINE_UNIFORM_BLOCK") -> "${message("graph.inlineUniform")} · $count B"
    address.isNotEmpty() -> kind + when {
        count < 0 -> "[∞]"
        count > 1 -> "[$count]"
        else -> ""
    }
    else -> kind.lowercase().replace('_', ' ') + if (count > 1) "[$count]" else ""
}

internal fun confidenceLabel(level: Confidence?) = when (level) {
    Confidence.VERIFIED -> message("gpu.captured")
    Confidence.PROBABLE -> message("gpu.probable")
    else -> message("graph.recorded")
}

internal class EdgeStrokes(width: Float, unit: Float = 1f) {
    val solid = BasicStroke(width)
    private val dashed = BasicStroke(width, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(7 * unit, 4 * unit), 0f)
    private val dotted = BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(unit, 4 * unit), 0f)

    fun forLevel(level: Confidence?) = when (level) {
        Confidence.VERIFIED -> solid
        Confidence.PROBABLE -> dashed
        else -> dotted
    }
}

internal fun Route.curve(): Path2D.Double {
    val path = Path2D.Double()
    path.moveTo(points.first().x.toDouble(), points.first().y.toDouble())
    for (i in 1 until points.lastIndex) {
        val a = points[i - 1]
        val b = points[i]
        val c = points[i + 1]
        val x = b.x.toDouble()
        val y = b.y.toDouble()
        fun bend(delta: Int) = (delta / 2.0).coerceIn(-9.0, 9.0)
        path.lineTo(x + bend(a.x - b.x), y + bend(a.y - b.y))
        path.quadTo(x, y, x + bend(c.x - b.x), y + bend(c.y - b.y))
    }
    path.lineTo(points.last().x.toDouble(), points.last().y.toDouble())
    return path
}

internal enum class Detail { OVERVIEW, SUMMARY, PORTS, EXPANDED }

internal fun Graphics2D.fitImage(
    image: BufferedImage, x: Int, y: Int, width: Int, height: Int,
    area: TransferArea? = null, sourceWidth: Long = 0, sourceHeight: Long = 0,
    pixel: Pair<Int, Int>? = null,
) {
    if (width <= 0 || height <= 0) return
    val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
    val w = maxOf(1, (image.width * scale).toInt())
    val h = maxOf(1, (image.height * scale).toInt())
    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    val left = x + (width - w) / 2
    val top = y + (height - h) / 2
    drawImage(image, left, top, w, h, null)
    if (sourceWidth <= 0 || sourceHeight <= 0) return
    val bounds = when {
        pixel != null -> java.awt.geom.Ellipse2D.Double(
            left + (pixel.first + 0.5) * w / sourceWidth - 6, top + (pixel.second + 0.5) * h / sourceHeight - 6, 12.0, 12.0,
        )
        area != null -> java.awt.geom.Rectangle2D.Double(
            left + area.x * w.toDouble() / sourceWidth, top + area.y * h.toDouble() / sourceHeight,
            area.width * w.toDouble() / sourceWidth, area.height * h.toDouble() / sourceHeight,
        )
        else -> return
    }
    val original = stroke
    color = JBColor.BLACK
    stroke = BasicStroke(3f)
    draw(bounds)
    color = JBColor.WHITE
    stroke = BasicStroke(1f)
    draw(bounds)
    stroke = original
}

internal fun detailAt(zoom: Double) = when {
    zoom < 0.35 -> Detail.OVERVIEW
    zoom < 0.70 -> Detail.SUMMARY
    zoom <= 1.25 -> Detail.PORTS
    else -> Detail.EXPANDED
}

/** Keep the editor typeface, with sizing controlled by the surrounding UI and graph zoom. */
internal fun graphCodeFont(size: Float): Font =
    EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN).deriveFont(size)

internal data class Port(val link: FrameEdge, val y: Int, val name: String, val code: CodeLine? = null)

internal fun disclosureIcon(expanded: Boolean) =
    if (expanded) UIUtil.getTreeExpandedIcon() else UIUtil.getTreeCollapsedIcon()

internal class Card(
    val node: FrameNode,
    val box: Box,
    graph: FrameGraph,
    labels: GraphLabels,
    val inputs: List<Port>,
    val outputs: List<Port>,
) {
    private val pass = node as? FrameNode.Pass
    private val symbol = node.symbol()
    private val headerHeight = pass?.let(::passHeaderHeight) ?: CARD_HEADER
    private val kind = pass?.kind
    private val resource = node as? FrameNode.Resource
    val binding = resource?.let { labels.bindingCard(it) }
    private val previous = resource?.let { graph.previous[it.id] }
    private val next = resource?.let { graph.next[it.id] }
    private val historyHeight = if (previous != null || next != null) 24 else 0
    private val writer = resource?.let { graph.incoming[it.id]?.singleOrNull() }
    private val area = writer?.access?.takeIf { it.partial }?.area
    val writtenBy = writer?.operation
    val shape = with(box) {
        RoundRectangle2D.Double(x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble(), 20.0, 20.0)
    }
    val title = labels.names.getValue(node.id)
    private val stages = (node as? FrameNode.Pass)?.shaders.orEmpty().map { stageName(it.stage) to it.displayName }
    private val visibleStages = if (stages.size > 3) stages.take(2) else stages
    private val samplers = pass?.samplers.orEmpty().map { it.sampler }
    private val signatures = pass?.event?.shaders.orEmpty().take(visibleStages.size).map(labels.code::entry)
    val ports = (inputs + outputs).sortedBy { it.y }
    fun portAt(x: Double, y: Double): Port? {
        if (pass == null || pass.stageRows == 0 || !shape.contains(x, y)) return null
        return ports.firstOrNull { kotlin.math.abs(it.y - y) <= 12 }
    }

    fun stageIndex(y: Double): Int? {
        val top = box.y + CARD_HEADER + 8
        if (y < top) return null
        return ((y - top) / 22).toInt().takeIf { it in signatures.indices }
    }

    fun stageAt(y: Double) = stageIndex(y)?.let(signatures::get)

    /** Keep finding hit targets on the same row as the declarations, including projected descriptor sets. */
    fun findingRows(note: ReviewNote): List<Pair<Int, Int>> = buildList {
        if (note.rewrite && next == note.related && next != null) {
            add(box.x + box.width / 3 to box.bottom - 12)
        }
        if (note.field != null && binding != null) {
            val index = binding.layout.indexOfFirst { it.text == note.field }
            if (index >= 0) add(box.right - 12 to box.y + CARD_HEADER + 36 + (binding.values.size + index) * 20)
        }
        if (pass == null) return@buildList
        if (note.shader != null) {
            val stage = pass.event.shaders.indexOf(note.shader)
            if (stage >= 0 && pass.stageRows > 0) {
                add(box.right - 14 to box.y + CARD_HEADER + 19 + minOf(stage, pass.stageRows - 1) * 22)
            }
        }
        for ((link, y) in ports) {
            if (link.access !in note.accesses) continue
            val x = if (link.from == pass.id) box.x + 14 else box.right - 14
            add(x to y)
        }
        for (access in note.accesses) {
            val group = pass.groups[access.group] ?: continue
            if (access.port in group.slotNumbers) add(box.right - 14 to box.y + group.anchor(access.port))
        }
    }.distinct()

    fun historyAt(x: Double, y: Double): NodeId.Version? {
        if (historyHeight == 0 || y !in (box.bottom - historyHeight).toDouble()..box.bottom.toDouble()) return null
        return when {
            x < box.x + box.width / 3 -> previous
            x > box.right - box.width / 3 -> next
            else -> null
        }
    }

    fun bindingAt(y: Double) = binding?.type?.takeIf {
        y in box.y + CARD_HEADER + 3.0..box.y + CARD_HEADER + 25.0
    }

    private val type = when {
        binding != null -> binding.type.text
        resource?.external == true -> message("graph.external")
        else -> resource?.type().orEmpty()
    }
    private val data = resource?.description
    private val slice = resource?.id?.region?.takeIf { data != null && data.width > 0 && (it.mip > 0 || it.layer > 0) }
    private val versionLabel = resource?.takeIf { !it.external && it.push == null }?.let {
        val producer = writtenBy?.let(graph.nodes::get) as? FrameNode.Pass
        val origin = producer?.kind?.takeIf { producer.transfer }?.let { kind -> message("graph.$kind") }
        listOfNotNull(origin, "v${it.id.generation}", "#${it.id.event}").joinToString(" · ")
    }
    private val targetLines = pass?.let(labels::transferLines).orEmpty()
    private val dimensions = when {
        data == null -> ""
        binding != null -> binding.size
        slice != null -> {
            val mip = slice.mip.toInt()
            "${maxOf(1L, data.width shr mip)} × ${maxOf(1L, data.height shr mip)}"
        }
        data.width > 0 -> "${data.width} × ${data.height}"
        else -> ""
    }
    private val summary = listOf(dimensions, data?.compactFormat().orEmpty())
        .filter { it.isNotBlank() }.joinToString("   ")
    private val imageRows = listOfNotNull(
        dimensions.takeIf { it.isNotBlank() }, data?.compactFormat()?.takeIf { it.isNotBlank() },
        if (resource?.external == true) message("graph.external") else null,
    )
    private val imageCaption = if (slice == null) imageRows.joinToString("  ·  ")
        else "$dimensions · ${message("graph.slice", slice.mip, slice.layer)}"
    private val operation = kind?.let { message("graph.$it") }?.takeUnless {
        it == title || pass?.transfer == true && pass.event.marker.isBlank()
    }
    private val subtitle = when {
        pass != null -> listOfNotNull(operation, "#${pass.event.id}").joinToString("  ·  ")
        binding != null -> binding.size
        else -> dimensions.ifEmpty { type }
    }
    private val event = pass?.let { "#${it.event.id}" }
    val tooltip = buildList {
        addAll(listOfNotNull(title, subtitle, type, summary, binding?.footer, binding?.more))
        addAll(targetLines)
        addAll(samplers)
        binding?.values?.mapTo(this) { it.text }
    }.filter { it.isNotBlank() }.distinct().joinToString(" · ")
    private val extra = if (stages.size > 3) message("graph.moreStages", stages.size - 2) else ""
    private val stageInputs = (node as? FrameNode.Pass)?.shaders.orEmpty().asReversed()
        .flatMap { it.inputs }.map { it.inputName() }.distinct()
    private val stageLine = if (stageInputs.isEmpty()) "" else
        "${message("graph.inputs")}: ${stageInputs.joinToString(", ")}"
    private val resourceLine = inputs.joinToString(", ") { it.name }
    private val values = resource?.push?.fields?.map { "${it.name} = ${it.value}" }
        ?: binding?.values.orEmpty().map { it.text }
    private class BindingRow(
        val address: String,
        label: String,
        val type: String,
        val status: String,
        val accessed: Boolean,
        val declaration: CodeLine?,
        val fields: List<String> = emptyList(),
    ) {
        val name = "$address $label"
    }

    private class Section(val group: DescriptorGroup, labels: GraphLabels) {
        val caption = group.label(short = true)
        val count = message("graph.setSummary", group.slots.size, group.accessed)
        val rows = group.inline.map { slot ->
            val block = group.uniforms[slot.slot]?.push
            val links = group.bySlot[slot.slot].orEmpty()
            val link = links.firstOrNull()
            val declaration = link?.let(labels.code::port)
            if (block != null) {
                val fields = block.fields.take(3).map { "${it.name} = ${it.value}" }
                return@map BindingRow(
                    "[${slot.slot}]", block.name, labels.inlineType(block),
                    message("graph.inlineSize", block.size), true, declaration, fields,
                )
            }
            val type = link?.let(labels::bufferType) ?: slot.typeLabel()
            val name = link?.let(labels::port) ?: type
            val access = links.map { it.access.mode.name }.distinct().joinToString(" / ")
            val address = slot.address.ifEmpty { slot.slot.toString() }
            BindingRow("[$address]", name, if (type == name) "" else type,
                access.ifBlank { slot.stateLabel() }, slot.status == "accessed", declaration)
        }
    }

    private val sections = (node as? FrameNode.Pass)?.groups?.values.orEmpty().map { Section(it, labels) }

    fun groupAt(y: Double): DescriptorGroup? {
        val local = y - box.y
        return sections.firstOrNull { local >= it.group.top && local < it.group.bottom }?.group
    }

    fun bindingTooltip(group: DescriptorGroup, slot: Int): String {
        val row = sections.first { it.group === group }.rows[group.inline.indexOfFirst { it.slot == slot }]
        return (listOf(row.name, row.declaration?.text ?: row.type, row.status) + row.fields)
            .filter { it.isNotBlank() }.joinToString(" · ")
    }

    // Keep details available to assistive technology even at overview zoom.
    val lines = buildList {
        add(title)
        stages.mapTo(this) { (stage, name) -> "$stage  $name" }
        listOf(stageLine, resourceLine, type, summary).filterTo(this) { it.isNotBlank() }
        addAll(targetLines)
        addAll(samplers)
        addAll(values)
        if (binding != null) addAll(listOf(binding.size, binding.footer, binding.category))
        previous?.let { add(message("graph.previousVersion", it.event.toString())) }
        next?.let { add(message("graph.nextVersion", it.event.toString())) }
        ports.mapTo(this) {
            it.code?.text ?: listOf(it.name, it.link.access.clearValue).filter(String::isNotBlank).joinToString(" · ")
        }
        for (section in sections) {
            add(section.caption)
            add(section.count)
            for (row in section.rows) {
                add(row.name)
                add(row.type)
                add(row.status)
                addAll(row.fields)
            }
        }
    }

    fun paint(
        g: Graphics2D,
        selected: Boolean,
        foreground: Color,
        surface: Color,
        detail: Detail,
        zoom: Double,
        strokes: GraphStrokes,
        preview: Preview?,
        code: Font,
        activeSet: Int? = null,
        outlineArea: Boolean = false,
        sample: List<BindingValue> = emptyList(),
        marked: Set<Int> = emptySet(),
        pixel: Pair<Int, Int>? = null,
    ) {
        val compact = detail < Detail.PORTS
        val tint = if (pass == null) surface else ColorUtil.mix(surface, symbol.accent, if (compact) 0.16 else 0.22)
        g.color = if (compact) tint else surface
        g.fill(shape)
        if (!compact && pass != null) {
            g.color = tint
            g.fillRoundRect(box.x + 4, box.y + 4, box.width - 8, CARD_HEADER - 6, 12, 12)
        }
        g.color = if (selected) focusColor else border
        g.stroke = when {
            selected -> strokes.selected
            resource?.external == true -> strokes.external
            else -> strokes.outline
        }
        g.draw(shape)
        if (compact) {
            g.compactCard(box, zoom, symbol, title, subtitle, event, preview?.image, foreground,
                ColorUtil.mix(tint, foreground, 0.78), binding != null)
            return
        }
        with(box) {
            val original = g.font
            val regular = original.deriveFont(maxOf(original.size2D, (11.5 / zoom).toFloat()))
            val small = regular.deriveFont(maxOf(regular.size2D - 1f, (11 / zoom).toFloat()))
            val metadata = code.deriveFont(small.size2D)
            val heading = regular.deriveFont(Font.BOLD)
            fun text(
                value: String,
                baseline: Int,
                font: Font,
                color: Color,
                left: Int = 12,
                limit: Int = width - 24,
                alignRight: Boolean = false,
            ) {
                if (value.isBlank()) return
                g.font = font
                g.color = color
                val clipped = g.clipText(value, limit)
                val offset = if (alignRight) limit - g.fontMetrics.stringWidth(clipped) else 0
                g.drawString(clipped, x + left + offset, baseline)
            }
            fun divider(at: Int) {
                g.color = separator
                g.stroke = cardOutline
                g.drawLine(x + 12, at, right - 12, at)
            }
            val caption = when {
                binding != null && zoom < 0.9 -> when (resource?.push?.source) {
                    "InlineUniform" -> message("graph.inlineShort")
                    "PushConstants" -> message("graph.pushShort")
                    "RootConstants" -> message("graph.rootShort")
                    else -> message("graph.buffer")
                }
                binding != null -> binding.category
                pass == null -> versionLabel ?: resource?.type().orEmpty().takeUnless { it == title }.orEmpty()
                else -> operation.orEmpty()
            }
            symbol.paint(g, x + 12.0, y + 7.0, 18.0)
            val eventWidth = event?.let { g.getFontMetrics(metadata).stringWidth(it) + 10 } ?: 0
            val captionWidth = minOf((width / 2 - eventWidth).coerceAtLeast(0), g.getFontMetrics(small).stringWidth(caption))
            val titleY = y + CARD_HEADER / 2 + g.getFontMetrics(heading).let { (it.ascent - it.descent) / 2 }
            text(title, titleY, heading, foreground, 36, width - 56 - captionWidth - eventWidth)
            text(caption, titleY, small, if (pass == null) neutral else foreground,
                width - 12 - captionWidth - eventWidth, captionWidth, true)
            if (event != null) {
                text(event, titleY, metadata, foreground, width - 12 - eventWidth, eventWidth, true)
            }
            if (pass == null && height > CARD_HEADER + 8) divider(y + CARD_HEADER)

            if (node is FrameNode.Resource) {
                val end = bottom - historyHeight
                val middle = centerY + (CARD_HEADER - historyHeight) / 2
                if (historyHeight > 0) {
                    divider(end)
                    val baseline = bottom - 7
                    if (previous != null) text("‹ #${previous.event}", baseline, metadata, focusColor, limit = width / 3 - 12)
                    if (next != null) text("#${next.event} ›", baseline, metadata, focusColor,
                        left = width * 2 / 3, limit = width / 3 - 12, alignRight = true)
                    val label = message("graph.writes")
                    val size = minOf(g.getFontMetrics(small).stringWidth(label), width / 3)
                    text(label, baseline, small, neutral, (width - size) / 2, size)
                }
                if (binding != null) {
                    g.font = if (g.getFontMetrics(code).stringWidth(binding.type.text) > width - 24) {
                        code.deriveFont(minOf(code.size2D, (10.5 / zoom).toFloat().coerceAtLeast(original.size2D)))
                    } else code
                    binding.type.paint(g, x + 12, y + CARD_HEADER + 19, width - 24, foreground, surface, false)
                    val samples = sample.ifEmpty { binding.layout }
                    val rows = binding.values + samples
                    for ((i, row) in rows.withIndex()) {
                        val baseline = y + CARD_HEADER + 40 + i * 20
                        val inset = if (baseline - 4 in marked) 18 else 0
                        val color = row.color
                        val detailText = if (detail == Detail.EXPANDED && row.offset >= 0) {
                            listOf("+${row.offset}", row.scalar).filter(String::isNotBlank).joinToString(" ")
                        } else ""
                        val more = if (i == rows.lastIndex) binding.more else ""
                        val trailing = listOf(detailText, more).filter(String::isNotBlank).joinToString(" · ")
                        val trailingWidth = minOf(width / 2, g.getFontMetrics(metadata).stringWidth(trailing))
                        if (trailingWidth > 0) {
                            text(trailing, baseline, metadata, neutral, width - trailingWidth - 12 - inset, trailingWidth, true)
                        }
                        if (color != null) {
                            g.color = color
                            g.fillRoundRect(x + 12, baseline - 10, 11, 11, 3, 3)
                            g.color = border
                            g.drawRoundRect(x + 12, baseline - 10, 11, 11, 3, 3)
                        }
                        val left = if (color != null) 30 else 12
                        val tint = if (sample.isEmpty() && row in binding.layout) neutral else foreground
                        text(row.text, baseline, metadata, tint, left, width - left - 20 - trailingWidth - inset)
                    }
                    divider(end - 28)
                    val size = minOf(g.getFontMetrics(metadata).stringWidth(binding.size), width / 2)
                    text(binding.size, end - 10, metadata, neutral, limit = size)
                    val available = width - size - 34
                    val rightText = binding.footer.takeIf { g.getFontMetrics(metadata).stringWidth(it) <= available }
                        ?: binding.location.ifBlank { binding.version }
                    text(rightText, end - 10, metadata, neutral, 22 + size, available, true)
                } else {
                    val image = preview?.image
                    if (image != null) {
                        val mip = node.id.region.mip.toInt()
                        g.fitImage(image, x + 12, y + CARD_HEADER + 8, width - 24, height - historyHeight - CARD_HEADER - 40,
                            area.takeIf { selected || outlineArea }, maxOf(1L, (data?.width ?: 0L) shr mip),
                            maxOf(1L, (data?.height ?: 0L) shr mip), pixel)
                        val size = minOf(width - 24, g.getFontMetrics(metadata).stringWidth(imageCaption))
                        text(imageCaption, end - 10, metadata, neutral, (width - size) / 2, size)
                    } else {
                        val rows = if (preview?.failure != null) imageRows + message("graph.noPreview") else imageRows
                        val icon = minOf(36, height - CARD_HEADER - rows.size * 18 - 24).coerceAtLeast(0)
                        val top = middle - (icon + rows.size * 18) / 2
                        if (icon >= 16) symbol.paint(g, x + (width - icon) / 2.0, top.toDouble(), icon.toDouble())
                        rows.forEachIndexed { i, value ->
                            val font = if (i < imageRows.size) metadata else small
                            val size = minOf(width - 24, g.getFontMetrics(font).stringWidth(value))
                            text(value, top + icon + 15 + i * 18, font,
                                if (i == 0) foreground else neutral, (width - size) / 2, size)
                        }
                    }
                }
            } else if (node is FrameNode.Pass) {
                val body = headerHeight - CARD_HEADER
                val middle = y + CARD_HEADER + body / 2
                val limit = width - 24
                val first = middle + 5 - (node.stageRows + samplers.size - 1) * 11
                if (node.stageRows == 0) targetLines.forEachIndexed { i, value ->
                    text(value, middle + 5 + (2 * i - targetLines.lastIndex) * 10, code,
                        if (i == 0) foreground else neutral, limit = limit)
                }
                val column = visibleStages.maxOfOrNull { g.getFontMetrics(small).stringWidth(it.first) }
                    ?.coerceAtMost(limit / 2) ?: 0
                visibleStages.forEachIndexed { i, (stage, name) ->
                    text(stage, first + 22 * i, small, neutral, limit = column)
                    val signature = signatures.getOrNull(i)
                    val space = limit - column - if (first + 22 * i - 5 in marked) 30 else 10
                    if (detail == Detail.EXPANDED && signature != null) {
                        g.font = code
                        signature.paint(g, x + 22 + column, first + 22 * i, space, foreground, surface, false)
                    } else text(name, first + 22 * i, code, foreground, 22 + column, space)
                }
                text(extra, first + 44, small, neutral, limit = limit)
                for ((i, sampler) in samplers.withIndex()) {
                    text(sampler, first + (node.stageRows + i) * 22, metadata, neutral)
                }
                for (section in sections) {
                    val group = section.group
                    val top = y + group.top
                    val active = activeSet == group.space
                    g.color = if (active) ColorUtil.toAlpha(focusColor, 36) else ColorUtil.toAlpha(foreground, 13)
                    g.fillRoundRect(x + 8, top, width - 16, DescriptorGroup.HEADER, 8, 8)
                    disclosureIcon(group.expanded).paintInGraph(g, x + 12, top + 8, 14)
                    val inset = if (top + DescriptorGroup.HEADER / 2 in marked) 18 else 0
                    val countWidth = g.getFontMetrics(small).stringWidth(section.count).coerceAtMost(width - 136 - inset)
                    text(section.caption, top + 20, regular, foreground, 30, width - countWidth - 54)
                    text(section.count, top + 20, small, neutral, width - 16 - countWidth - inset, countWidth, true)
                    for ((i, row) in section.rows.withIndex()) {
                        val baseline = y + group.rowTop(i) + 17
                        val declaration = row.declaration
                        if (declaration != null) {
                            val gutter = g.getFontMetrics(code).stringWidth(row.address).coerceAtMost(width / 3)
                            text(row.address, baseline, code, neutral, 30, gutter)
                            val available = width - gutter - if (baseline - 4 in marked) 72 else 54
                            val full = g.getFontMetrics(code).stringWidth(declaration.text) <= available
                            if (full || declaration.jump == null) {
                                g.font = code
                                declaration.paint(g, x + 38 + gutter, baseline, available, foreground, surface, false)
                            } else {
                                text(declaration.jump.label, baseline, code, foreground, 38 + gutter, available)
                            }
                            continue
                        }
                        val status = row.type.ifBlank { row.status }
                        val statusWidth = if (detail == Detail.EXPANDED) {
                            g.getFontMetrics(small).stringWidth(status).coerceAtMost(width / 2 - 16)
                        } else 0
                        val color = if (row.accessed) foreground else neutral
                        text(row.name, baseline, code, color, 30, width - statusWidth - 54)
                        if (statusWidth > 0) {
                            text(status, baseline, small, neutral, width - 16 - statusWidth, statusWidth, true)
                        }
                    }
                }
                if (inputs.isNotEmpty() || outputs.isNotEmpty()) {
                    if (body > 0 || sections.isNotEmpty()) divider(portY - 17)
                    fun ports(items: List<Port>, output: Boolean) {
                        if (items.isEmpty()) return
                        val both = node.stageRows == 0 && inputs.isNotEmpty() && outputs.isNotEmpty()
                        for ((link, portY, name, declaration) in items) {
                            val inset = if (portY in marked) 18 else 0
                            val limit = (if (both) width / 2 - 20 else width - 24) - inset
                            val start = if (output) width - limit - 12 else 12
                            if (kind == OperationKind.CLEAR && link.access.clearValue.isNotBlank()) {
                                val value = link.access.clearValue
                                val space = minOf(limit * 2 / 3, g.getFontMetrics(code).stringWidth(value))
                                text(name, portY + 4, regular, foreground, start, limit - space - 8)
                                text(value, portY + 4, code, foreground, start + limit - space, space, true)
                            } else if (declaration == null) text(name, portY + 4, code, foreground, start, limit, output)
                            else {
                                g.font = code
                                declaration.paint(g, x + start, portY + 4, limit, foreground, surface, output)
                            }
                        }
                    }
                    ports(inputs, false)
                    ports(outputs, true)
                }
            }
            g.font = original
        }
    }

}

internal fun Graphics2D.clipText(text: String, width: Int): String = SwingUtilities.layoutCompoundLabel(
    fontMetrics, text, null, 0, 0, 0, 0, java.awt.Rectangle(width, fontMetrics.height),
    java.awt.Rectangle(), java.awt.Rectangle(), 0,
)
