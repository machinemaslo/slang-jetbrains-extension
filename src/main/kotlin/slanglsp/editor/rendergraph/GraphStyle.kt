package slanglsp.editor.rendergraph

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.MultipleGradientPaint
import java.awt.RadialGradientPaint
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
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
import slanglsp.gpu.graph.STAGE_STEP
import slanglsp.gpu.graph.fieldCenter
import slanglsp.gpu.graph.passHeaderHeight
import slanglsp.renderdoc.DescriptorSlot
import slanglsp.renderdoc.Preview
import slanglsp.renderdoc.TransferArea

internal class GraphStrokes(zoom: Double) {
    private val unit = (1 / zoom).toFloat()
    val outline = BasicStroke(unit)
    val selected = BasicStroke(2f * unit)
    val focus = BasicStroke(1.5f * unit, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(3 * unit, 3 * unit), 0f)
    val external = BasicStroke(unit, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(5 * unit, 4 * unit), 0f)
    val preserved = BasicStroke(1.6f * unit, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
        floatArrayOf(10 * unit, 3 * unit, 2 * unit, 3 * unit), 0f)
    val port = BasicStroke(1.5f * unit)
    val normal = EdgeStrokes((if (zoom < 0.7) 1.15f else 1.35f) * unit, unit)
    val dependency = EdgeStrokes(1.75f * unit, unit)
    val active = EdgeStrokes(2.5f * unit, unit)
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
    val solid = BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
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
        fun bend(delta: Int) = (delta / 2.0).coerceIn(-12.0, 12.0)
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
    pixel: Pair<Int, Int>? = null, cardSurface: Color? = null,
) {
    if (width <= 0 || height <= 0) return
    val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
    val w = maxOf(1, (image.width * scale).toInt())
    val h = maxOf(1, (image.height * scale).toInt())
    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    val left = x + (width - w) / 2
    val top = y + (height - h) / 2
    drawImage(image, left, top, w, h, null)
    // Keep the entire image visible when a region or individual pixel is marked.
    if (cardSurface != null && area == null && pixel == null) {
        val arc = minOf(10, w / 4, h / 4).toDouble()
        val corners = Path2D.Double(Path2D.WIND_EVEN_ODD)
        // drawImage rounds to device pixels. Cover its outermost pixels at fractional origins.
        corners.append(Rectangle2D.Double(left - 1.0, top - 1.0, w + 2.0, h + 2.0), false)
        corners.append(RoundRectangle2D.Double(left.toDouble(), top.toDouble(), w.toDouble(), h.toDouble(), arc, arc), false)
        color = cardSurface
        fill(corners)
    }
    if (sourceWidth <= 0 || sourceHeight <= 0) return
    val bounds = when {
        pixel != null -> java.awt.geom.Ellipse2D.Double(
            left + (pixel.first + 0.5) * w / sourceWidth - 6, top + (pixel.second + 0.5) * h / sourceHeight - 6, 12.0, 12.0,
        )
        area != null -> Rectangle2D.Double(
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

internal fun detailAt(scale: Double, uiScale: Double = 1.0) = when {
    scale < uiScale * 35 / 100 -> Detail.OVERVIEW
    scale < uiScale * 70 / 100 -> Detail.SUMMARY
    scale <= uiScale * 125 / 100 -> Detail.PORTS
    else -> Detail.EXPANDED
}

/** Keep the editor typeface, with sizing controlled by the surrounding UI and graph zoom. */
internal fun graphCodeFont(size: Float): Font =
    EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN).deriveFont(size)

/** Use the UI family's semibold face where available. AWT's synthetic semibold often maps to plain. */
internal fun Font.headingFont(): Font {
    val face = Font("$family SemiBold", Font.PLAIN, size)
    return if (face.fontName.equals("$family SemiBold", ignoreCase = true)) face.deriveFont(size2D)
    else deriveFont(Font.BOLD)
}

internal class GraphFonts(uiScale: Double, zoom: Double, detail: Detail) {
    private val ui = JBFont.regular()
    // A look and feel may keep the default point size even as the IDE scale increases.
    private val base = maxOf(13f, (ui.size2D / uiScale).toFloat())
    private val compact = detail < Detail.PORTS
    val regular = ui.deriveFont(Font.PLAIN, if (compact) base else maxOf(base, (11.5 / zoom).toFloat()))
    val small = regular.deriveFont(if (compact) base - 1f else maxOf(base - 1f, (11 / zoom).toFloat()))
    val title = regular.headingFont()
    val operation: Font = title.deriveFont(title.size2D + 2f)
    val code = if (compact) regular else graphCodeFont(regular.size2D)
    val metadata: Font = code.deriveFont(small.size2D)
}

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

internal data class Port(val link: FrameEdge, val y: Int, val name: String, val code: CodeLine? = null) {
    // Keep the local identifier next to its socket, even when the declaration is too wide.
    val type = when {
        code == null -> ""
        code.jump == null -> code.portType
        else -> {
            val semantic = link.access.takeIf { it.evidence == "ColorTarget" }?.bindingLabel().orEmpty()
            listOf(code.portType, semantic).filter(String::isNotBlank).joinToString(" · ")
        }
    }
    val typeCode = code?.highlightType(type)
}

// Only source-backed types are Slang. Reflected summaries can contain localized prose.
private fun CodeLine.highlightType(label: String) = if (jump != null && label.isNotBlank()) CodeLine(label) else null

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
    private val shape = roundedBox(if (pass == null) 20.0 else 24.0)

    private fun roundedBox(arc: Double) = with(box) {
        RoundRectangle2D.Double(x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble(), arc, arc)
    }

    fun shapeAt(zoom: Double): RoundRectangle2D.Double {
        if (zoom >= 0.6) return shape
        val arc = minOf(shape.arcWidth * 0.6 / zoom, box.height / 3.0, box.width / 3.0)
        return roundedBox(arc)
    }

    val title = labels.names.getValue(node.id)
    private val stages = pass?.shaders.orEmpty().map { stageName(it.stage) to it.fileName }
    private val visibleStages = if (stages.size > 3) stages.take(2) else stages
    private val samplers = pass?.samplers.orEmpty().map { it.sampler }
    private val signatures = pass?.shaders.orEmpty().take(visibleStages.size).map { labels.code.entry(it.key) }
    val ports = (inputs + outputs).sortedBy { it.y }
    val bindingRows = buildMap {
        for ((link, y) in ports) put(link, y)
        for (group in pass?.groups?.values.orEmpty()) {
            for (link in group.links) put(link, box.y + group.anchor(link.access.port))
        }
    }

    fun portAt(x: Double, y: Double): Port? {
        if (pass == null || pass.stageRows == 0 || !shape.contains(x, y)) return null
        return ports.firstOrNull { kotlin.math.abs(it.y - y) <= 12 }
    }

    private fun stageIndex(y: Double): Int? {
        if (pass == null) return null
        val top = box.y + pass.stageCenter(0) - STAGE_STEP / 2
        if (y < top) return null
        return ((y - top) / STAGE_STEP).toInt().takeIf { it in signatures.indices }
    }

    fun stageAt(y: Double) = stageIndex(y)?.let(signatures::get)

    /** Keep finding hit targets on the same row as the declarations, including projected descriptor sets. */
    fun findingRows(note: ReviewNote): List<Pair<Int, Int>> = buildList {
        if (note.rewrite && next == note.related && next != null) {
            add(box.x + box.width / 3 to box.bottom - 12)
        }
        if (note.field != null && binding != null && resource != null) {
            val index = binding.layout.indexOfFirst { it.text == note.field }
            if (index >= 0) add(box.right - 12 to box.y + resource.fieldCenter(index))
        }
        if (pass == null) return@buildList
        if (note.shader != null) {
            val stage = pass.shaders.indexOfFirst { it.key == note.shader }
            if (stage >= 0 && pass.stageRows > 0) {
                add(box.right - 14 to box.y + pass.stageCenter(minOf(stage, pass.stageRows - 1)))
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

    private val typeCenter = box.y + CARD_HEADER + 10
    fun bindingAt(y: Double) = binding?.type?.takeIf { kotlin.math.abs(y - typeCenter) <= 10 }

    private val type = when {
        binding != null -> binding.type.text
        resource?.external == true -> message("graph.external")
        else -> resource?.type().orEmpty()
    }
    // The full declaration stays on the pass, in the tooltip and at expanded zoom.
    private val shortType = when {
        resource?.push != null && type.startsWith("ConstantBuffer<") -> type.removePrefix("ConstantBuffer<").removeSuffix(">")
        type.startsWith("RWStructuredBuffer<") -> type.removePrefix("RWStructuredBuffer<").removeSuffix(">")
        type.startsWith("StructuredBuffer<") -> type.removePrefix("StructuredBuffer<").removeSuffix(">")
        else -> type
    }
    private val shortCode = binding?.type?.highlightType(shortType)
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
    private val format = data?.compactFormat().orEmpty()
    private val summary = listOf(dimensions, format)
        .filter { it.isNotBlank() }.joinToString("   ")
    private val imageRows = listOfNotNull(
        dimensions.takeIf { it.isNotBlank() }, format.takeIf { it.isNotBlank() },
        if (resource?.external == true) message("graph.external") else null,
    )
    private val sliceLabel = slice?.let { message("graph.slice", it.mip, it.layer) }
    private val operation = kind?.let { message("graph.$it") }?.takeUnless {
        it == title || pass?.transfer == true && pass.event.marker.isBlank()
    }
    private val subtitle = when {
        pass != null -> listOfNotNull(operation, "#${pass.event.id}").joinToString("  ·  ")
        binding != null -> binding.size
        else -> dimensions.ifEmpty { type }
    }
    private val event = pass?.let { "#${it.event.id}" }
    private val compactEvent = event ?: writtenBy?.let { "#${it.event}" }
    val tooltip = buildList {
        addAll(listOfNotNull(title, subtitle, type, summary, sliceLabel, versionLabel ?: binding?.version,
            binding?.location, binding?.more))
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
        val label: String,
        val type: String,
        val status: String,
        val accessed: Boolean,
        val declaration: CodeLine?,
        val fields: List<String> = emptyList(),
    ) {
        val name = "$address $label"
        val typeCode = declaration?.highlightType(declaration.portType)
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
        listOfNotNull(stageLine, resourceLine, type, summary, sliceLabel, versionLabel).filterTo(this) { it.isNotBlank() }
        addAll(targetLines)
        addAll(samplers)
        addAll(values)
        if (binding != null) {
            add(binding.size)
            add(binding.category)
            if (versionLabel == null) add(binding.version)
            if (binding.location.isNotBlank()) add(binding.location)
        }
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
        colors: CardColors,
        detail: Detail,
        zoom: Double,
        strokes: GraphStrokes,
        preview: Preview?,
        fonts: GraphFonts,
        activeSet: Int? = null,
        outlineArea: Boolean = false,
        sample: List<BindingValue> = emptyList(),
        marked: Set<Int> = emptySet(),
        pixel: Pair<Int, Int>? = null,
        highlightedRows: Set<Int> = emptySet(),
        changedStages: Map<Int, String> = emptyMap(),
        dispatch: String? = null,
    ) {
        val compact = detail < Detail.PORTS
        val surface = colors.surface
        val foreground = colors.foreground
        val secondary = colors.secondary
        val shaderPass = pass != null && pass.stageRows > 0
        val tint = if (shaderPass) colors.headerTint(symbol, detail) else null
        val outline = shapeAt(zoom)
        g.paint = if (tint == null) surface else box.headerGradient(tint, surface, compact, headerHeight)
        g.fill(outline)
        g.color = if (selected || resource?.external == true) colors.border else colors.outline
        g.stroke = when {
            selected -> strokes.selected
            resource?.external == true -> strokes.external
            else -> strokes.outline
        }
        g.draw(outline)
        if (compact) {
            g.compactCard(box, zoom, symbol, title, subtitle, if (preview?.image == null) event else compactEvent,
                preview?.image, colors, detail, fonts, tint ?: surface)
            return
        }
        with(box) {
            // Paint highlights first so they never tint shader text, swatches or preview pixels.
            g.color = colors.highlight
            for (row in highlightedRows) {
                g.fillRoundRect(x + 6, row - 11, width - 12, 22, 10, 10)
            }
            fun highlighted(baseline: Int) = highlightedRows.any { baseline - it in -9..9 }
            // Use the peak tint as the contrast bound for every label over the fade.
            fun rowSurface(baseline: Int) = when {
                highlighted(baseline) -> colors.highlight
                tint != null && baseline <= y + headerHeight + 5 -> tint
                else -> surface
            }

            val original = g.font
            val regular = fonts.regular
            val small = fonts.small
            val code = fonts.code
            val metadata = fonts.metadata
            fun text(
                value: String,
                baseline: Int,
                font: Font,
                color: Color,
                left: Int = 14,
                limit: Int = width - 28,
                alignRight: Boolean = false,
                background: Color = rowSurface(baseline),
            ) {
                if (value.isBlank() || limit <= 0) return
                g.font = font
                g.color = if (background === surface) color else color.readableOn(background, foreground)
                val clipped = g.clipText(value, limit)
                val offset = if (alignRight) limit - g.fontMetrics.stringWidth(clipped) else 0
                g.drawString(clipped, x + left + offset, baseline)
            }
            fun divider(at: Int) {
                g.color = colors.divider
                g.stroke = strokes.outline
                g.drawLine(x + 14, at, right - 14, at)
            }
            fun variable(
                name: String, type: String, typeCode: CodeLine?, declaration: CodeLine?, baseline: Int, left: Int, available: Int,
                output: Boolean = false, column: Int = 0,
            ) {
                val metrics = g.getFontMetrics(code)
                if (detail == Detail.EXPANDED && declaration != null && metrics.stringWidth(declaration.text) <= available) {
                    g.font = code
                    declaration.paint(g, x + left, baseline, available, foreground, rowSurface(baseline), output)
                    return
                }
                val nameWidth = minOf(available, metrics.stringWidth(name))
                val nameLeft = if (output) left + available - nameWidth else left
                text(name, baseline, code, foreground, nameLeft, nameWidth, output)
                val slot = maxOf(nameWidth, column)
                val space = available - slot - 14
                if (space > 24) {
                    val typeLeft = if (output) left else left + slot + 14
                    if (typeCode != null) {
                        g.font = metadata
                        typeCode.paint(g, x + typeLeft, baseline, space, secondary, rowSurface(baseline), output)
                    } else {
                        text(type, baseline, metadata, secondary, typeLeft, space, output)
                    }
                }
            }

            val caption = when {
                versionLabel != null -> versionLabel
                binding != null && zoom < 0.9 -> when (resource?.push?.source) {
                    "InlineUniform" -> message("graph.inlineShort")
                    "PushConstants" -> message("graph.pushShort")
                    "RootConstants" -> message("graph.rootShort")
                    else -> message("graph.buffer")
                }
                binding != null -> binding.category
                pass == null -> resource?.type().orEmpty().takeUnless { it == title }.orEmpty()
                dispatch != null -> listOfNotNull(operation, dispatch).joinToString(" · ")
                else -> operation.orEmpty()
            }
            val titleFont = if (shaderPass) fonts.operation else fonts.title
            val titleLeft = if (shaderPass) 48 else 40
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
            if (node is FrameNode.Resource) {
                val end = bottom - historyHeight
                val middle = centerY + (CARD_HEADER - historyHeight) / 2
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
                    if (detail == Detail.EXPANDED) {
                        g.font = code
                        binding.type.paint(g, x + 14, typeCenter + 4, width - 28, foreground, surface, false)
                    } else if (shortCode != null) {
                        g.font = metadata
                        shortCode.paint(g, x + 14, typeCenter + 4, width - 28, secondary, surface, false)
                    } else {
                        text(shortType, typeCenter + 4, metadata, secondary)
                    }
                    binding.paintFields(g, node, title, box, end, colors, code, metadata,
                        detail == Detail.EXPANDED, sample, marked, highlightedRows)
                } else {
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
            } else if (node is FrameNode.Pass) {
                val body = headerHeight - CARD_HEADER
                val middle = y + CARD_HEADER + body / 2
                val limit = width - 28
                val first = y + node.stageCenter(0) + 5
                if (node.stageRows == 0) targetLines.forEachIndexed { i, value ->
                    text(value, middle + 5 + (2 * i - targetLines.lastIndex) * 10, code,
                        if (i == 0) foreground else secondary, limit = limit)
                }
                val singleCompute = kind == OperationKind.COMPUTE && stages.size == 1
                val column = if (singleCompute) 0 else visibleStages.maxOfOrNull {
                    g.getFontMetrics(small).stringWidth(it.first)
                }?.coerceAtMost(limit / 2) ?: 0
                visibleStages.forEachIndexed { i, (stage, name) ->
                    val baseline = first + STAGE_STEP * i
                    if (!singleCompute) text(stage, baseline, small, secondary, titleLeft, column)
                    val offset = titleLeft + if (singleCompute) 0 else column + 10
                    val signature = signatures.getOrNull(i)
                    val changed = changedStages[baseline - 5]
                    val space = width - 14 - offset - if (baseline - 5 in marked) 20 else 0
                    if (changed != null) {
                        val status = message("graph.sourceDiffers")
                        val statusWidth = minOf(space / 2, g.getFontMetrics(small).stringWidth(status))
                        text(changed.ifBlank { name }, baseline, code, foreground, offset, space - statusWidth - 10)
                        text(status, baseline, small, colors.link, offset + space - statusWidth, statusWidth, true)
                    } else if (detail == Detail.EXPANDED && signature != null) {
                        g.font = code
                        signature.paint(g, x + offset, baseline, space, foreground, rowSurface(baseline), false)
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
                            variable(row.label, declaration.portType, row.typeCode, declaration, baseline, 38 + gutter, available)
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
                if (inputs.isNotEmpty() || outputs.isNotEmpty()) {
                    if (body > 0 || sections.isNotEmpty()) divider(portY - 17)
                    fun ports(items: List<Port>, output: Boolean) {
                        if (items.isEmpty()) return
                        val both = node.stageRows == 0 && inputs.isNotEmpty() && outputs.isNotEmpty()
                        val metrics = g.getFontMetrics(code)
                        val nameColumn = if (both) 0 else items.maxOf { metrics.stringWidth(it.name) }.coerceAtMost(width / 3)
                        for (port in items) {
                            val (link, portY, name, declaration) = port
                            val inset = if (portY in marked) 18 else 0
                            val limit = (if (both) width / 2 - 20 else width - 28) - inset
                            val start = if (output) width - limit - 14 else 14
                            if (kind == OperationKind.CLEAR && link.access.clearValue.isNotBlank()) {
                                val value = link.access.clearValue
                                val space = minOf(limit * 2 / 3, g.getFontMetrics(code).stringWidth(value))
                                text(name, portY + 4, regular, foreground, start, limit - space - 8)
                                text(value, portY + 4, code, foreground, start + limit - space, space, true)
                            } else {
                                variable(name, port.type, port.typeCode, declaration, portY + 4, start, limit, output, nameColumn)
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
