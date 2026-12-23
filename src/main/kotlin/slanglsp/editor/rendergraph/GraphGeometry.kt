package slanglsp.editor.rendergraph

import java.awt.Rectangle
import java.awt.geom.Rectangle2D
import slanglsp.gpu.graph.GraphLayout

internal class GraphGeometry(val layout: GraphLayout, markerScale: Double) {
    private val bySource = trunks(layout.routes)
    val stems = SpatialIndex(bySource.values.toList()) { it.path.bounds }
    val paths = SpatialIndex(layout.routes.map { Connector(it, bySource[it.edge.from], markerScale) }) { it.bounds }
    val preserved = SpatialIndex(layout.preserved.map(::Connector)) { it.bounds }
    val boxes = SpatialIndex(layout.boxes.entries.toList()) { (_, box) ->
        Rectangle(box.x, box.y, box.width, box.height)
    }
}

/**
 * Layout already puts neighboring components and columns together. Bound consecutive ranges so
 * clipping and picking can skip whole subtrees without changing paint order or nearest-edge ties.
 */
internal class SpatialIndex<T>(val items: List<T>, boundsOf: (T) -> Rectangle) {
    class Branch(val start: Int, val end: Int) {
        val bounds = Rectangle(0, 0, -1, -1)
        var after = 0
    }

    private val branches = buildList {
        fun index(start: Int, end: Int): Rectangle {
            val branch = Branch(start, end)
            add(branch)
            if (end - start <= 8) {
                for (i in start until end) branch.bounds.add(boundsOf(items[i]))
            } else {
                val middle = (start + end) ushr 1
                branch.bounds.add(index(start, middle))
                branch.bounds.add(index(middle, end))
            }
            branch.after = size
            return branch.bounds
        }
        if (items.isNotEmpty()) index(0, items.size)
    }

    /** The caller checks exact shapes within each candidate leaf. Straight connectors can have zero height. */
    inline fun candidates(area: Rectangle2D, visit: (T) -> Unit) {
        var i = 0
        while (i < branches.size) {
            val branch = branches[i++]
            val box = branch.bounds
            if (box.maxX < area.minX || box.minX > area.maxX || box.maxY < area.minY || box.minY > area.maxY) {
                i = branch.after
            } else if (branch.after == i) {
                for (j in branch.start until branch.end) visit(items[j])
            }
        }
    }
}
