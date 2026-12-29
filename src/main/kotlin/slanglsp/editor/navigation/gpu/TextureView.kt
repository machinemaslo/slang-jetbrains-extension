package slanglsp.editor.navigation.gpu

import com.intellij.ui.JBColor
import com.intellij.ui.paint.PaintUtil
import com.intellij.ui.scale.ScaleContext
import com.intellij.util.ui.ImageUtil
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import slanglsp.renderdoc.Texels

private fun rgbImage(width: Int, height: Int) = ImageUtil.createImage(
    ScaleContext.createIdentity(), width.toDouble(), height.toDouble(), BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
)

private fun difference(left: Int, right: Int): Int {
    fun channel(shift: Int) = abs(((left shr shift) and 255) - ((right shr shift) and 255)) shl shift
    return channel(16) or channel(8) or channel(0)
}

internal fun difference(a: BufferedImage, b: BufferedImage): BufferedImage {
    require(a.width == b.width && a.height == b.height)
    val image = rgbImage(a.width, a.height)
    val pixels = (image.raster.dataBuffer as DataBufferInt).data
    var index = 0
    for (y in 0 until a.height) for (x in 0 until a.width) {
        pixels[index++] = difference(a.getRGB(x, y), b.getRGB(x, y))
    }
    return image
}

/** Display coordinates are logical Swing pixels. Sampling always uses the selected mip's grid. */
internal class TextureView(
    val image: BufferedImage, val width: Int, val height: Int, val x: Int = 0, val y: Int = 0,
    val texels: Texels? = null, val prior: Texels? = null,
) {
    fun point(bounds: Rectangle, mouse: Point): Point? {
        if (!bounds.contains(mouse)) return null
        return Point(
            x + ((mouse.x - bounds.x).toLong() * width / bounds.width).toInt(),
            y + ((mouse.y - bounds.y).toLong() * height / bounds.height).toInt(),
        )
    }

    fun values(point: Point): String? {
        val tile = texels ?: return null
        if (point.x - x !in 0 until width || point.y - y !in 0 until height) return null
        val index = (point.y - y) * width + point.x - x
        fun components(source: Texels) = (0 until source.spec.channels).joinToString { source.value(index, it).toString() }
        val current = components(tile)
        return "${tile.spec.component}   " + (prior?.let { "${components(it)} → " }.orEmpty()) + current
    }
}

/** Numeric values always come from Texels. Only display channels are clamped and quantized. */
internal suspend fun Texels.display(channel: Int, prior: Texels? = null): BufferedImage {
    val image = rgbImage(spec.width, spec.height)
    val pixels = (image.raster.dataBuffer as DataBufferInt).data
    val context = currentCoroutineContext()
    fun Texels.byte(index: Int, component: Int): Int {
        val v = value(index, component)
        return if (v.isNaN()) 0 else (v.coerceIn(0.0, 1.0) * 255).roundToInt()
    }
    fun Texels.rgb(i: Int) = when {
        channel >= 0 -> byte(i, channel) * 0x010101
        spec.channels == 1 -> byte(i, 0) * 0x010101
        else -> (byte(i, 0) shl 16) or (byte(i, 1) shl 8) or byte(i, 2)
    }
    for (i in pixels.indices) {
        if (i % 4096 == 0) context.ensureActive()
        val current = rgb(i)
        pixels[i] = if (prior == null) current else difference(prior.rgb(i), current)
    }
    return image
}

internal class TextureCanvas(pick: (Point) -> Unit) : JComponent() {
    var view: TextureView? = null
        private set
    var selection: Point? = null
        set(value) {
            field = value
            repaint()
        }
    private var fit = true

    fun pixelAt(point: Point) = view?.point(imageBounds(), point)

    init {
        isFocusable = true
        val listener = object : MouseAdapter() {
            private var start: Point? = null
            override fun mousePressed(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) start = e.point
            }

            override fun mouseDragged(e: MouseEvent) {
                val origin = start ?: return
                scrollRectToVisible(visibleRect.apply { translate(origin.x - e.x, origin.y - e.y) })
            }

            override fun mouseReleased(e: MouseEvent) {
                start = null
            }

            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) pixelAt(e.point)?.let(pick)
            }
        }
        addMouseListener(listener)
        addMouseMotionListener(listener)
    }

    fun showImage(value: TextureView?, zoom: Int = 1) {
        view = value
        fit = zoom == 0
        val image = value?.image
        preferredSize = if (image == null || fit) Dimension() else Dimension(image.width * zoom, image.height * zoom)
        revalidate()
        repaint()
    }

    private fun imageBounds(): Rectangle {
        val size = preferredSize
        if (fit) {
            val image = view?.image ?: return Rectangle()
            val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
            size.setSize(maxOf(1, (image.width * scale).roundToInt()), maxOf(1, (image.height * scale).roundToInt()))
        }
        return Rectangle((width - size.width) / 2, (height - size.height) / 2, size.width, size.height)
    }

    override fun paintComponent(g: Graphics) {
        val data = view ?: return
        val bounds = imageBounds()
        g.drawImage(data.image, bounds.x, bounds.y, bounds.width, bounds.height, null)
        val point = selection ?: return
        if (point.x - data.x !in 0 until data.width || point.y - data.y !in 0 until data.height) return
        val x = bounds.x + ((point.x - data.x + 0.5) * bounds.width / data.width).toInt()
        val y = bounds.y + ((point.y - data.y + 0.5) * bounds.height / data.height).toInt()
        val radius = JBUI.scale(6)
        g.color = JBColor.BLACK
        g.drawOval(x - radius, y - radius, radius * 2, radius * 2)
        g.color = JBColor.WHITE
        g.drawOval(x - radius + 1, y - radius + 1, radius * 2 - 2, radius * 2 - 2)
    }
}
