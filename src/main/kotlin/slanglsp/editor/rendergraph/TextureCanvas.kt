package slanglsp.editor.rendergraph

import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.swing.JPanel
import kotlin.math.roundToInt

internal class TextureCanvas(val viewport: TextureViewport) : JPanel(BorderLayout()) {
    var preview: BufferedImage? = null
    var frame: TextureFrame? = null
    var wipe = 50
    var pixel: Pair<Int, Int>? = null
    var pinned = false

    fun transform() = viewport.transform(width, height)

    fun showingPrior(): Boolean {
        val x = pixel?.first ?: return false
        if (frame?.rendered?.prior == null) return false
        val t = transform()
        return t.left + (x + 0.5) * t.scale < width * wipe / 100
    }

    fun displayColor(): Int? {
        val (x, y) = pixel ?: return null
        val query = frame?.query
        val t = transform()
        val image = frame?.rendered?.let { if (showingPrior()) it.prior else it.current } ?: preview ?: return null
        val u = if (query == null) x.toLong() * image.width / t.width else Math.floorDiv(x - query.x, query.step).toLong()
        val v = if (query == null) y.toLong() * image.height / t.height else Math.floorDiv(y - query.y, query.step).toLong()
        if (u !in 0L until image.width.toLong() || v !in 0L until image.height.toLong()) return null
        return image.getRGB(u.toInt(), v.toInt())
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val t = transform()
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, if (t.scale >= 1)
                RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR else RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            fun draw(image: BufferedImage, x: Int = 0, y: Int = 0, width: Int = t.width, height: Int = t.height) {
                graphics.drawImage(image, (t.left + x * t.scale).roundToInt(), (t.top + y * t.scale).roundToInt(),
                    (width * t.scale).roundToInt(), (height * t.scale).roundToInt(), null)
            }
            val tile = frame?.rendered
            val query = frame?.query
            if (tile == null || query == null) {
                preview?.let { draw(it) }
            } else {
                val width = minOf(t.width - query.x, tile.current.width * query.step)
                val height = minOf(t.height - query.y, tile.current.height * query.step)
                draw(tile.current, query.x, query.y, width, height)
                if (tile.prior != null) {
                    val split = this.width * wipe / 100
                    graphics.color = markerColor
                    graphics.drawLine(split, 0, split, this.height)
                    graphics.clipRect(0, 0, split, this.height)
                    draw(tile.prior, query.x, query.y, width, height)
                }
            }
        } finally {
            graphics.dispose()
        }
        val selected = pixel
        if (pinned && selected != null) {
            g.color = markerColor
            val x = (t.left + (selected.first + 0.5) * t.scale).roundToInt()
            val y = (t.top + (selected.second + 0.5) * t.scale).roundToInt()
            g.drawOval(x - 6, y - 6, 12, 12)
        }
    }
}
