package slanglsp.editor.rendergraph

import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import kotlin.math.roundToInt
import slanglsp.gpu.graph.NodeId

internal class GraphPainter(
    private val scene: GraphScene,
    private val selection: GraphSelection,
    private val findings: GraphFindings,
    private val content: GraphContent,
    private val transform: GraphTransform,
    private val keyboardFocus: Boolean,
) {
    private val style = GraphStyle(transform)
    private val detail get() = style.detail
    private val zoom get() = style.zoom
    private val strokes get() = style.strokes
    private val geometry = scene.geometry(detail)
    private val primary = selection.hoverTrace.ifEmpty { selection.direct }
    private val tracing = selection.selected != null || selection.hoverTrace.isNotEmpty()

    fun paint(graphics: Graphics, canvas: GraphCanvas) {
        val g = graphics.create() as Graphics2D
        try {
            val palette = GraphPalette(canvas.background, canvas.foreground)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            if (keyboardFocus && selection.selected == null && selection.historyEvent == null) {
                val inset = JBUI.scale(2)
                g.color = palette.focus
                g.stroke = BasicStroke(inset.toFloat())
                g.drawRect(inset, inset, canvas.width - 2 * inset, canvas.height - 2 * inset)
            }
            g.translate(transform.originX, transform.originY)
            g.scale(transform.scale, transform.scale)
            g.font = style.fonts.regular
            val clip = g.clipBounds ?: transform.visible(canvas.width, canvas.height).bounds
            clip.grow(maxOf(16, (4 / zoom).roundToInt()), maxOf(28, (9 / zoom).roundToInt()))
            paintPaths(g, palette, clip)
            paintCards(g, palette, clip)
            if (detail >= Detail.PORTS) paintSockets(g, palette, clip)
        } finally {
            g.dispose()
        }
    }

    private fun GraphPalette.pathColor(active: Boolean, related: Boolean) = when {
        active -> activePath
        related -> dependency
        tracing -> quietPath
        else -> connection
    }

    private fun pathStroke(active: Boolean, related: Boolean) = when {
        active -> strokes.active
        related -> strokes.dependency
        else -> strokes.normal
    }

    private fun paintPaths(g: Graphics2D, palette: GraphPalette, clip: Rectangle) {
        // Prior attachment contents continue through a partial clear without a shader read.
        geometry.preserved.candidates(clip) { connector ->
            g.color = when {
                connector.edge in primary -> palette.activePath
                !tracing -> palette.preserved
                else -> palette.quietPreserved
            }
            g.stroke = strokes.preserved
            g.draw(connector.hitPath)
        }
        geometry.stems.candidates(clip) { trunk ->
            val active = trunk.links.any { it in primary }
            val related = trunk.links.any { it in selection.trace }
            g.color = palette.pathColor(active, related)
            g.stroke = pathStroke(active, related).forLevel(trunk.confidence)
            g.draw(trunk.path)
        }
        geometry.paths.candidates(clip) { connector ->
            val bounds = connector.bounds
            if (!g.hitClip(bounds.x - 8, bounds.y - 8, bounds.width + 16, bounds.height + 16)) return@candidates
            val link = connector.edge
            val active = link in primary
            val related = link in selection.trace
            g.color = palette.pathColor(active, related)
            val style = pathStroke(active, related)
            g.stroke = style.forLevel(link.confidence)
            if (zoom < 0.18) {
                g.draw(connector.hitPath)
                return@candidates
            }
            g.draw(connector.line)
            g.stroke = style.solid
            g.draw(connector.chevron)
        }
    }

    private fun paintCards(g: Graphics2D, palette: GraphPalette, clip: Rectangle) {
        geometry.boxes.candidates(clip) { (id, box) ->
            val card = scene.cards.getValue(id)
            if (!g.hitClip(box.x - 6, box.y - 18, box.width + 12, box.height + 46)) return@candidates
            val relatedVersion = id is NodeId.Version && id.generation > 0 &&
                id.resource == (selection.selected as? NodeId.Version)?.resource
            val active = (selection.historyEvent ?: selection.selected) == id
            val colors = when {
                active -> palette.selected
                selection.hovered(id) -> palette.hovered
                !tracing || id in selection.highlighted || relatedVersion || id in selection.hoverNodes -> palette.normal
                else -> palette.unrelated
            }
            val notes = findings.annotations[id].orEmpty()
            val note = selection.currentNote?.takeIf { scene.anchor(it) == id } ?: notes.firstOrNull()
            val rows = highlightedRows(card)
            CardPainter(g, style, card, colors, active, rows, selection, findings, content).paint(box, note?.pixel)
            if (active && keyboardFocus) {
                val gap = 4.0 / zoom
                val arc = card.shapeAt(box, zoom).arcWidth + 2 * gap
                g.color = palette.focus
                g.stroke = strokes.focus
                g.draw(RoundRectangle2D.Double(box.x - gap, box.y - gap,
                    box.width + 2 * gap, box.height + 2 * gap, arc, arc))
            } else if ((relatedVersion || id == selection.currentNote?.related) && id != selection.selected && !active) {
                g.color = palette.selectedOutline
                g.stroke = strokes.external
                g.draw(card.shapeAt(box, zoom))
            }
            if (note == null) return@candidates
            val radius = box.badgeRadius(zoom).roundToInt()
            val left = box.right - radius * 2
            val top = box.y - radius
            g.color = colors.surface
            g.fillOval(left, top, radius * 2, radius * 2)
            note.category.paint(g, left, top, radius * 2, colors.surface)
            if (detail >= Detail.PORTS) {
                for ((position, items) in findings.rowNotes[id].orEmpty()) {
                    val item = selection.currentNote?.takeIf { it in items } ?: items.first()
                    val (x, y) = position
                    val rowColor = if (y in rows) colors.highlight else colors.surface
                    item.category.paint(g, x - 8, y - 8, 16, rowColor)
                }
                if (findings.showCaption(id, notes)) {
                    g.color = palette.foreground
                    val more = if (notes.size > 1) " (+${notes.size - 1})" else ""
                    g.drawString(g.clipText(note.caption, box.width - g.fontMetrics.stringWidth(more)) + more,
                        box.x, box.bottom + 18)
                }
            }
        }
    }

    private fun highlightedRows(card: Card): Set<Int> {
        val id = card.node.id
        if (detail < Detail.PORTS || !tracing) return emptySet()
        return buildSet {
            if (selection.hoverTrace.isNotEmpty() || selection.selected is NodeId.Version || selection.activeGroup != null ||
                selection.currentNote?.accesses?.isNotEmpty() == true
            ) {
                for ((link, y) in card.bindingRows) {
                    if (link in primary) add(y)
                }
            }
            selection.currentNote?.let { current ->
                for ((position, items) in findings.rowNotes[id].orEmpty()) {
                    if (current in items) add(position.second)
                }
            }
        }
    }

    private fun paintSockets(g: Graphics2D, palette: GraphPalette, clip: Rectangle) {
        g.stroke = strokes.port
        val circle = Ellipse2D.Double()
        fun socket(point: slanglsp.gpu.graph.Point, output: Boolean, active: Boolean, related: Boolean) {
            if (!g.hitClip(point.x - 7, point.y - 7, 14, 14)) return
            val r = (if (active) 4.0 else 3.0) / zoom
            circle.setFrameFromCenter(point.x.toDouble(), point.y.toDouble(), point.x + r, point.y + r)
            val color = palette.pathColor(active, related)
            g.color = if (output) color else palette.normal.surface
            g.fill(circle)
            g.color = color
            g.draw(circle)
        }
        geometry.stems.candidates(clip) { trunk ->
            socket(trunk.socket, true, trunk.links.any { it in primary }, trunk.links.any { it in selection.trace })
        }
        geometry.paths.candidates(clip) { connector ->
            val active = connector.edge in primary
            val related = connector.edge in selection.trace
            if (connector.trunk == null) socket(connector.output, true, active, related)
            socket(connector.input, false, active, related)
        }
    }
}
