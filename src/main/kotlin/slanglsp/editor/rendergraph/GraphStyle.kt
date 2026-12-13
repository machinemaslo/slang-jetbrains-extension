package slanglsp.editor.rendergraph

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.Shape
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.SwingUtilities
import slanglsp.SlangBundle.message
import slanglsp.gpu.Confidence
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.Route

internal val focusColor = JBColor.namedColor("Component.focusColor", JBColor(0x3574F0, 0x82AEFF))
private val texture = JBColor(0x087966, 0x47BDA5)
private val buffer = JBColor(0x096D85, 0x63C8DD)
private val graphics = JBColor(0x245FBE, 0x82AEFF)
private val compute = JBColor(0x7544B5, 0xC1A0FF)
private val transfer = JBColor(0x965900, 0xE9B766)
internal val neutral = JBColor(0x626975, 0xA7AFBD)
private val verified = JBColor(0x287439, 0x81D590)
private val dashed = BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(6f, 4f), 0f)

internal fun edgeColor(level: Confidence?) = when (level) {
    Confidence.VERIFIED -> verified
    Confidence.PROBABLE -> transfer
    else -> neutral
}

internal fun confidenceLabel(level: Confidence?) = when (level) {
    Confidence.VERIFIED -> message("gpu.captured")
    Confidence.PROBABLE -> message("gpu.probable")
    else -> message("graph.recorded")
}

private val thin = BasicStroke(1.35f)
private val strong = BasicStroke(2.4f)

internal fun edgeStroke(active: Boolean = false) = if (active) strong else thin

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

internal fun detailAt(zoom: Double) = when {
    zoom < 0.4 -> Detail.OVERVIEW
    zoom < 0.75 -> Detail.SUMMARY
    zoom <= 1.25 -> Detail.PORTS
    else -> Detail.EXPANDED
}

internal data class Port(val link: FrameEdge, val y: Int, val name: String, val binding: String)

internal class Card(
    val node: FrameNode,
    val box: Box,
    graph: FrameGraph,
    labels: GraphLabels,
    val inputs: List<Port>,
    val outputs: List<Port>,
) {
    private val kind = (node as? FrameNode.Pass)?.kind
    private val resource = node as? FrameNode.Resource
    private val isBuffer = resource?.description?.kind == "Buffer"
    private val diamond = node is FrameNode.Pass && node.transfer && maxOf(inputs.size, outputs.size) <= 1
    private val terminal = resource != null && !resource.external && graph.outgoing[node.id].isNullOrEmpty()
    private val accent = when {
        resource?.external == true -> neutral
        isBuffer -> buffer
        resource != null -> texture
        diamond -> transfer
        kind == OperationKind.COMPUTE || kind == OperationKind.RAYS -> compute
        else -> graphics
    }
    val shape: Shape = with(box) {
        when {
            diamond -> Polygon(
                intArrayOf(x, x + width / 2, right, x + width / 2), intArrayOf(centerY, y, centerY, bottom), 4,
            )
            kind == OperationKind.COMPUTE || kind == OperationKind.RAYS -> Polygon(
                intArrayOf(x, x + 14, right - 14, right, right, right - 14, x + 14, x),
                intArrayOf(y + 14, y, y, y + 14, bottom - 14, bottom, bottom, bottom - 14), 8,
            )
            else -> {
                val arc = if (resource == null) 24.0 else 6.0
                RoundRectangle2D.Double(x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble(), arc, arc)
            }
        }
    }
    val title = labels.names.getValue(node.id)
    private val stages = (node as? FrameNode.Pass)?.shaders.orEmpty().map { stageName(it.stage) to it.displayName }
    private val visibleStages = if (stages.size > 3) stages.take(2) else stages
    private val type = if (resource?.external == true) message("graph.external") else resource?.type().orEmpty()
    private val data = resource?.description
    private val dimensions = when {
        data == null -> ""
        isBuffer && data.size > 0 -> "${data.size} B"
        data.width > 0 -> "${data.width} × ${data.height}"
        else -> ""
    }
    private val summary = listOf(dimensions, data?.compactFormat().orEmpty())
        .filter { it.isNotBlank() }.joinToString("   ")
    private val operation = kind?.let { message("graph.$it") }?.takeUnless { it == title }
    private val extra = if (stages.size > 3) message("graph.moreStages", stages.size - 2) else ""
    private val inputTitle = if (inputs.isEmpty()) "" else message("graph.inputs")
    private val outputTitle = if (outputs.isEmpty()) "" else message("graph.outputs")
    val lines = listOf(title) + stages.map { (stage, name) -> "$stage  $name" } + listOf(type, summary)

    fun paint(g: Graphics2D, selected: Boolean, foreground: Color, detail: Detail) {
        g.color = ColorUtil.toAlpha(accent, if (selected) 50 else 24)
        g.fill(shape)
        g.color = accent
        g.stroke = if (resource?.external == true) dashed else BasicStroke(1.6f)
        g.draw(shape)
        with(box) {
            if (terminal) g.drawRoundRect(x + 5, y + 5, width - 10, height - 10, 4, 4)
            if (selected) {
                g.color = focusColor
                g.stroke = BasicStroke(3f)
                g.drawRoundRect(x - 5, y - 5, width + 10, height + 10, 12, 12)
            }
            val regular = g.font
            val small = regular.deriveFont(regular.size2D * if (detail == Detail.SUMMARY) 1.15f else 0.9f)
            val heading = regular.deriveFont(Font.BOLD, regular.size2D * when (detail) {
                Detail.OVERVIEW -> 2.2f
                Detail.SUMMARY -> 1.4f
                else -> 1.15f
            })
            fun text(
                value: String,
                baseline: Int,
                font: Font,
                color: Color,
                left: Int = 16,
                limit: Int = width - 32,
                alignRight: Boolean = false,
            ) {
                if (value.isBlank()) return
                g.font = font
                g.color = color
                val clipped = g.clipText(value, limit)
                val offset = if (alignRight) limit - g.fontMetrics.stringWidth(clipped) else 0
                g.drawString(clipped, x + left + offset, baseline)
            }
            if (diamond && detail >= Detail.PORTS) {
                paintTransfer(g, heading, small, foreground)
            } else if (diamond || detail == Detail.OVERVIEW) {
                if (resource == null) {
                    g.font = heading
                    g.color = foreground
                    val clipped = g.clipText(title, if (diamond) width / 2 else width - 32)
                    val baseline = centerY + (g.fontMetrics.ascent - g.fontMetrics.descent) / 2
                    g.drawString(clipped, x + (width - g.fontMetrics.stringWidth(clipped)) / 2, baseline)
                } else {
                    g.color = accent
                    val left = x + width / 2 - 24
                    if (isBuffer) {
                        for (i in -1..1) g.fillRoundRect(left, centerY + i * 14 - 5, 48, 10, 4, 4)
                    } else {
                        g.stroke = BasicStroke(4f)
                        g.drawRoundRect(left, centerY - 18, 48, 36, 5, 5)
                        g.fillOval(left + 30, centerY - 12, 9, 9)
                        g.fillPolygon(
                            intArrayOf(left + 4, left + 16, left + 26, left + 33, left + 44),
                            intArrayOf(centerY + 13, centerY - 6, centerY + 6, centerY, centerY + 13), 5,
                        )
                    }
                }
            } else if (node is FrameNode.Resource) {
                text(type, y + 25, small, accent)
                text(title, y + 53, heading, foreground)
                if (detail == Detail.PORTS) text(summary, y + 81, regular, neutral)
                if (detail == Detail.EXPANDED) {
                    text(dimensions, y + 75, small, neutral)
                    text(data?.format.orEmpty(), y + 92, small, neutral)
                }
            } else if (node is FrameNode.Pass) {
                val event = if (operation == null) "#${node.event.id}" else "$operation  ·  #${node.event.id}"
                val eventWidth = if (detail >= Detail.PORTS) g.getFontMetrics(small).stringWidth(event) + 10 else 0
                text(title, y + 28, heading, foreground, limit = width - 32 - eventWidth)
                if (eventWidth > 0) text(event, y + 27, small, neutral, alignRight = true)
                g.color = ColorUtil.toAlpha(accent, 90)
                g.stroke = BasicStroke(1f)
                g.drawLine(x + 14, y + 39, right - 14, y + 39)
                val column = visibleStages.maxOfOrNull { g.getFontMetrics(small).stringWidth(it.first) }
                    ?.coerceAtMost(116) ?: 0
                visibleStages.forEachIndexed { i, (stage, name) ->
                    text(stage, y + 59 + 22 * i, small, neutral, limit = column)
                    val valueFont = if (detail == Detail.SUMMARY) small else regular
                    text(name, y + 59 + 22 * i, valueFont, foreground, 26 + column, width - 42 - column)
                }
                text(extra, y + 103, small, neutral)
                if (detail >= Detail.PORTS) {
                    fun ports(items: List<Port>, label: String, output: Boolean) {
                        if (items.isEmpty()) return
                        val both = inputs.isNotEmpty() && outputs.isNotEmpty()
                        val limit = if (both) width / 2 - 24 else width - 32
                        val start = if (output) width - limit - 16 else 16
                        text(label, portY - 18, small, accent, start, limit, output)
                        for (port in items) {
                            text(port.name, port.y + 4, regular, foreground, start, limit, output)
                            if (detail == Detail.EXPANDED) {
                                text(port.binding, port.y + 20, small, neutral, start, limit, output)
                            }
                        }
                    }
                    ports(inputs, inputTitle, false)
                    ports(outputs, outputTitle, true)
                }
            }
            g.font = regular
        }
    }

    private fun paintTransfer(g: Graphics2D, heading: Font, small: Font, foreground: Color) = with(box) {
        val center = x + width / 2
        fun row(value: String, offset: Int, font: Font, side: Int = 0) {
            g.font = font
            g.color = if (offset < 0) foreground else neutral
            val metrics = g.fontMetrics
            val baseline = centerY + offset + (metrics.ascent - metrics.descent) / 2
            // Both the top and the bottom of the text must fit inside the sloped sides.
            val distance = maxOf(centerY - baseline + metrics.ascent, baseline + metrics.descent - centerY)
            val half = (width / 2 - distance * width / height - 12).coerceAtLeast(0)
            val limit = if (side == 0) half * 2 else (half - 8).coerceAtLeast(0)
            val text = g.clipText(value, limit)
            val length = metrics.stringWidth(text)
            val left = when (side) {
                -1 -> center - half
                1 -> center + half - length
                else -> center - length / 2
            }
            g.drawString(text, left, baseline)
        }
        row(title, -21, heading)
        inputs.firstOrNull()?.let { row(it.name, 0, small, -1) }
        outputs.firstOrNull()?.let { row(it.name, 0, small, 1) }
        row("#${(node as FrameNode.Pass).event.id}", 21, small)
    }
}

private fun Graphics2D.clipText(text: String, width: Int): String = SwingUtilities.layoutCompoundLabel(
    fontMetrics, text, null, 0, 0, 0, 0, java.awt.Rectangle(width, fontMetrics.height),
    java.awt.Rectangle(), java.awt.Rectangle(), 0,
)
