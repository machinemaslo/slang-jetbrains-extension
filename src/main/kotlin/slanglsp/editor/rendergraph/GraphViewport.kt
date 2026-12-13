package slanglsp.editor.rendergraph

import com.intellij.ui.components.Magnificator
import com.intellij.ui.components.ZoomableViewport
import java.awt.BorderLayout
import java.awt.Point
import javax.swing.JPanel

/** IntelliJ finds a ZoomableViewport ancestor of the component under the pinch gesture. */
internal class GraphViewport(private val canvas: GraphCanvas) : JPanel(BorderLayout()), ZoomableViewport {
    private var anchor: Point? = null
    private var previous = 1.0
    private val zoom = Magnificator { factor, point ->
        canvas.zoom(factor, point)
        point
    }

    init {
        add(canvas, BorderLayout.CENTER)
    }

    override fun getMagnificator() = zoom

    override fun magnificationStarted(at: Point) {
        anchor = Point(at)
        previous = 1.0
    }

    override fun magnify(magnification: Double) {
        val point = anchor ?: return
        // The platform reports a cumulative change, not a per-event zoom multiplier.
        val factor = if (magnification < 0) 1 / (1 - magnification) else 1 + magnification
        if (factor != previous) zoom.magnify(factor / previous, point)
        previous = factor
    }

    override fun magnificationFinished(magnification: Double) {
        magnify(magnification)
        anchor = null
    }
}
