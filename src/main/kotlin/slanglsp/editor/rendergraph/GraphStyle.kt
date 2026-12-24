package slanglsp.editor.rendergraph

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.graph.Route
import slanglsp.renderdoc.TransferArea

/** Shared by all cards and paths in a single paint pass. */
internal class GraphStyle(transform: GraphTransform) {
    val detail = transform.detail
    val zoom = transform.zoom
    val fonts = GraphFonts(transform.uiScale, zoom, detail)
    val strokes = GraphStrokes(zoom)
}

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
        pixel != null -> Ellipse2D.Double(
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
    val metadata: Font = if (compact) small else code.deriveFont(maxOf(base - 1f, (10 / zoom).toFloat()))
}

internal fun disclosureIcon(expanded: Boolean) =
    if (expanded) UIUtil.getTreeExpandedIcon() else UIUtil.getTreeCollapsedIcon()

internal fun Graphics2D.clipText(text: String, width: Int): String = SwingUtilities.layoutCompoundLabel(
    fontMetrics, text, null, 0, 0, 0, 0, Rectangle(width, fontMetrics.height),
    Rectangle(), Rectangle(), 0,
)
