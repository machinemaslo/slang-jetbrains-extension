package slanglsp.editor.rendergraph

import java.awt.geom.Rectangle2D
import kotlin.math.abs
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId

/** Coordinates are in the current layout's graph space. */
internal data class GraphPointer(
    val x: Double,
    val y: Double,
    val detail: Detail,
    val zoom: Double,
    val current: ReviewNote?,
)

/** Hover, navigation and tooltips share the same target and level-of-detail rules. */
internal class GraphHit(
    val pointer: GraphPointer,
    val card: Card?,
    val note: ReviewNote?,
    val trunk: NodeId.Version?,
    val edge: FrameEdge?,
    val preserved: FrameEdge?,
) {
    private val rows = card?.takeIf { pointer.detail >= Detail.PORTS }
    val history = rows?.historyAt(pointer.x, pointer.y)
    val binding = rows?.bindingAt(pointer.y)?.jump
    val port = rows?.portAt(pointer.y)
    val stage = rows?.stageAt(pointer.y)
    val group = rows?.groupAt(pointer.y)
    val slot = rows?.let { group?.slotAt(pointer.y - it.box.y) }
    val resource = card?.node?.id as? NodeId.Version ?: trunk
    val links = when {
        resource != null -> emptyList()
        card == null -> listOfNotNull(edge ?: preserved)
        group != null -> if (slot == null) group.links else group.bySlot[slot].orEmpty()
        else -> listOfNotNull(port?.link)
    }
    val interactive = resource != null || links.isNotEmpty() || stage?.jump != null || group != null ||
        history != null || binding != null || note != null
}

internal class GraphHitTester(
    private val scene: GraphScene,
    private val findings: GraphFindings,
) {
    // Swing's tooltip manager can ask for the target of the same move the canvas just handled.
    // A new scene or set of findings gets its own tester.
    private var last: GraphHit? = null

    fun hit(pointer: GraphPointer): GraphHit {
        last?.takeIf { it.pointer == pointer }?.let { return it }
        val (x, y, detail, zoom, current) = pointer
        val geometry = scene.geometry(detail)
        val detailed = detail >= Detail.PORTS
        val card = cardAt(x, y, geometry, zoom)
        val note = noteAt(x, y, geometry, detailed, zoom, current)
        val trunk = if (card == null) trunkAt(x, y, geometry, zoom) else null
        val gap = card == null && trunk == null
        val radius = 6 / zoom
        val margin = maxOf(radius, if (detailed) 7.0 else 15.0)
        val edge = if (gap) closest(x, y, geometry.paths, radius, margin, zoom >= 0.18) else null
        val preserved = if (gap && edge == null) closest(x, y, geometry.preserved, radius, margin, false) else null
        return GraphHit(pointer, card, note, trunk, edge, preserved).also { last = it }
    }

    fun cardAt(x: Double, y: Double, geometry: GraphGeometry, zoom: Double): Card? {
        geometry.boxes.candidates(Rectangle2D.Double(x, y, 0.0, 0.0)) { (id, box) ->
            if (x < box.x || x > box.right || y < box.y || y > box.bottom) return@candidates
            val card = scene.cards.getValue(id)
            if (card.shapeAt(box, zoom).contains(x, y)) return card
        }
        return null
    }

    private fun trunkAt(x: Double, y: Double, geometry: GraphGeometry, zoom: Double): NodeId.Version? {
        val radius = minOf(5 / zoom, 7.0)
        geometry.stems.candidates(around(x, y, radius)) {
            if (x in it.socket.x.toDouble()..it.x + radius && (abs(it.socket.y - y) <= radius ||
                    x >= it.x - radius && y in it.top - radius..it.bottom + radius)
            ) return it.source
        }
        return null
    }

    private fun closest(
        x: Double, y: Double, paths: SpatialIndex<Connector>, radius: Double, margin: Double, markers: Boolean,
    ): FrameEdge? {
        var closest: FrameEdge? = null
        var best = radius * radius
        paths.candidates(around(x, y, margin)) { connector ->
            val bounds = connector.bounds
            if (x < bounds.minX - margin || x > bounds.maxX + margin ||
                y < bounds.minY - margin || y > bounds.maxY + margin
            ) return@candidates
            if (markers && connector.chevron.bounds2D.contains(x, y)) return connector.edge
            val distance = connector.distanceSquared(x, y)
            if (distance < best) {
                closest = connector.edge
                best = distance
            }
        }
        return closest
    }

    private fun noteAt(
        x: Double, y: Double, geometry: GraphGeometry, detailed: Boolean, zoom: Double, current: ReviewNote?,
    ): ReviewNote? {
        if (findings.annotations.isEmpty()) return null
        geometry.boxes.candidates(around(x, y, maxOf(22.0, 9 / zoom))) { (id, box) ->
            val notes = findings.annotations[id] ?: return@candidates
            if (x < box.x || x > box.right) return@candidates
            if (detailed) {
                for ((position, items) in findings.rowNotes[id].orEmpty()) {
                    if (abs(y - position.second) > 10) continue
                    if (position.second in findings.changedStages[id].orEmpty()) return items.first { it.shader != null }
                    if (abs(x - position.first) <= 10) return current?.takeIf { it in items } ?: items.first()
                }
            }
            val radius = box.badgeRadius(zoom)
            val badge = x >= box.right - 2 * radius && abs(y - box.y) <= radius
            val caption = detailed && findings.showCaption(id, notes) && y in box.bottom.toDouble()..box.bottom + 22.0
            if (badge || caption) return current?.takeIf { scene.anchor(it) == id } ?: notes.first()
        }
        return null
    }

    private fun around(x: Double, y: Double, radius: Double) =
        Rectangle2D.Double(x - radius, y - radius, radius * 2, radius * 2)
}

internal fun Box.badgeRadius(zoom: Double) = minOf(9 / zoom, height / 4.0, width / 5.0)
