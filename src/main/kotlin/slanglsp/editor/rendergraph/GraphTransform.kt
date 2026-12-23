package slanglsp.editor.rendergraph

import com.intellij.ui.scale.JBUIScale
import java.awt.Point
import java.awt.geom.Rectangle2D
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.GraphLayout

internal class GraphTransform {
    val uiScale: Double get() = JBUIScale.scale(1f).toDouble()
    var scale: Double = uiScale
    var originX = 0.0
    var originY = 0.0
    val detail get() = detailAt(scale, uiScale)
    val zoom get() = scale / uiScale

    fun visible(width: Int, height: Int) = Rectangle2D.Double(-originX / scale, -originY / scale, width / scale, height / scale)

    fun center(box: Box, width: Int, height: Int) {
        originX = width / 2.0 - (box.x + box.width / 2) * scale
        originY = height / 2.0 - box.centerY * scale
    }

    fun fit(scene: GraphScene, width: Int, height: Int) {
        fun fitScale(layout: GraphLayout) = minOf(uiScale, width.toDouble() / layout.width, height.toDouble() / layout.height)
        val normal = fitScale(scene.layout)
        scale = if (detailAt(normal, uiScale) >= Detail.PORTS) normal else {
            minOf(uiScale * 69 / 100, fitScale(scene.geometry(Detail.SUMMARY).layout))
        }
        val graphLayout = scene.geometry(detail).layout
        originX = (width - graphLayout.width * scale) / 2
        originY = (height - graphLayout.height * scale) / 2
    }

    fun setScale(scene: GraphScene, hits: GraphHitTester, requested: Double, anchor: Point, sized: Boolean) {
        val next = requested.coerceIn(minOf(scale, uiScale * 0.05), uiScale * 4)
        val geometry = scene.geometry(detail)
        val before = geometry.layout
        val after = scene.geometry(detailAt(next, uiScale)).layout
        var x = (anchor.x - originX) / scale
        var y = (anchor.y - originY) / scale
        if (after !== before && sized) {
            // Preserve the point under the cursor as the summary gains its rows.
            val id = hits.cardAt(x, y, geometry, zoom)?.node?.id
            if (id == null) {
                x *= after.width.toDouble() / before.width
                y *= after.height.toDouble() / before.height
            } else {
                val old = before.boxes.getValue(id)
                val box = after.boxes.getValue(id)
                x = box.x + (x - old.x) * box.width / old.width
                y = box.y + (y - old.y) * box.height / old.height
            }
        }
        originX = anchor.x - x * next
        originY = anchor.y - y * next
        scale = next
    }
}
