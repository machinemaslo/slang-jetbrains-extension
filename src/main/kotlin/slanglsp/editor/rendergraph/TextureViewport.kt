package slanglsp.editor.rendergraph

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery

internal data class ImageTransform(
    val width: Int,
    val height: Int,
    val scale: Double,
    val left: Double,
    val top: Double,
) {
    fun texel(x: Int, y: Int): Pair<Int, Int>? {
        val u = floor((x - left) / scale).toInt()
        val v = floor((y - top) / scale).toInt()
        return if (u in 0 until width && v in 0 until height) u to v else null
    }
}

internal class TextureViewport {
    var width = 1
        private set
    var height = 1
        private set
    private var scale = 0.0
    private var dx = 0.0
    private var dy = 0.0
    val fitted get() = scale == 0.0

    fun reset(selection: Inspection?, request: ImageRequest?) {
        val mip = request?.mip?.toInt() ?: 0
        width = maxOf(1, (selection?.resource?.width ?: 1L).toInt() shr mip)
        height = maxOf(1, (selection?.resource?.height ?: 1L).toInt() shr mip)
        zoom(0.0)
    }

    fun transform(w: Int, h: Int): ImageTransform {
        val fit = minOf(w.toDouble() / width, h.toDouble() / height).coerceAtLeast(0.00001)
        val s = if (fitted) fit else scale
        return ImageTransform(width, height, s, (w - width * s) / 2 + dx, (h - height * s) / 2 + dy)
    }

    fun pan(x: Int, y: Int) {
        dx += x
        dy += y
    }

    fun zoom(value: Double) {
        scale = value
        dx = 0.0
        dy = 0.0
    }

    fun zoomAt(w: Int, h: Int, x: Int, y: Int, rotation: Double) {
        val current = transform(w, h).scale
        val next = (current * 1.2.pow(-rotation)).coerceIn(0.001, 128.0)
        dx = x - w / 2.0 - (x - w / 2.0 - dx) * next / current
        dy = y - h / 2.0 - (y - h / 2.0 - dy) * next / current
        scale = next
    }

    fun query(request: ImageRequest, w: Int, h: Int, mode: CompareMode): ReplayQuery {
        val t = transform(w, h)
        val span = maxOf(minOf(width.toDouble(), w / t.scale), minOf(height.toDouble(), h / t.scale))
        val step = ceil(span / 1024).toInt().coerceAtLeast(1)
        val x = (-t.left / t.scale).toInt().coerceIn(0, maxOf(0, width - 1024 * step))
        val y = (-t.top / t.scale).toInt().coerceIn(0, maxOf(0, height - 1024 * step))
        return ReplayQuery(QueryKind.TEXELS, request, x = x, y = y, step = step, compare = mode != CompareMode.CURRENT)
    }
}
