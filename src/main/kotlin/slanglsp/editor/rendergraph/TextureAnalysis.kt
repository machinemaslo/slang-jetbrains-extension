package slanglsp.editor.rendergraph

import com.intellij.ui.paint.PaintUtil
import com.intellij.ui.scale.ScaleContext
import com.intellij.util.ui.ImageUtil
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import slanglsp.renderdoc.Texels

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

internal enum class CompareMode { CURRENT, WIPE, DIFFERENCE }

internal data class Mapping(
    val channels: Int = 7,
    val exposure: Double = 0.0,
    val low: Double = 0.0,
    val high: Double = 1.0,
    val markInvalid: Boolean = false,
    val mode: CompareMode = CompareMode.CURRENT,
)

internal class Statistics {
    var low = Double.POSITIVE_INFINITY
    var high = Double.NEGATIVE_INFINITY
    var invalid = 0
    var firstInvalid = -1
    val bins = IntArray(64)
    var changed = 0
    val minima = DoubleArray(4) { Double.POSITIVE_INFINITY }
    val maxima = DoubleArray(4) { Double.NEGATIVE_INFINITY }
    val constant get() = invalid == 0 && minima.indices.all { minima[it] >= maxima[it] }
}

internal data class RenderedTile(
    val current: BufferedImage,
    val prior: BufferedImage?,
    val statistics: Statistics,
)

/** Statistics always describe the untransformed current values, including hidden channels. */
internal suspend fun renderTile(tile: Texels, prior: Texels?, mapping: Mapping, histogram: Boolean = true): RenderedTile {
    val spec = tile.spec
    require(prior == null || prior.spec == spec)
    val context = currentCoroutineContext()
    val stats = Statistics()
    // Each raster entry is one captured texel, independent of the monitor's scale.
    fun image() = ImageUtil.createImage(
        ScaleContext.createIdentity(), spec.width.toDouble(), spec.height.toDouble(),
        BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
    )
    val now = image()
    val old = if (prior != null && mapping.mode == CompareMode.WIPE) image() else null
    val pixels = (now.raster.dataBuffer as DataBufferInt).data
    val original = (old?.raster?.dataBuffer as? DataBufferInt)?.data
    val exposure = 2.0.pow(mapping.exposure)
    val range = mapping.high - mapping.low
    val single = mapping.channels.countOneBits() == 1 || spec.channels == 1
    fun encode(value: Double): Int = (((value * exposure - mapping.low) / range).coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
    for (i in pixels.indices) {
        if (i % 8192 == 0) context.ensureActive()
        var rgb = 0
        var previous = 0
        var changed = false
        var invalid = false
        for (c in 0 until spec.channels) {
            val v = tile.value(i, c)
            val u = prior?.value(i, c) ?: v
            if (v.isFinite()) {
                stats.low = minOf(stats.low, v)
                stats.high = maxOf(stats.high, v)
                stats.minima[c] = minOf(stats.minima[c], v)
                stats.maxima[c] = maxOf(stats.maxima[c], v)
            } else invalid = true
            if (u != v) changed = true
            if ((mapping.channels and (1 shl c)) == 0) continue
            val value = encode(if (mapping.mode == CompareMode.DIFFERENCE) abs(v - u) else v)
            if (single) {
                rgb = value * 0x010101
                previous = encode(u) * 0x010101
            } else if (c < 3) {
                rgb = rgb or (value shl (16 - 8 * c))
                previous = previous or (encode(u) shl (16 - 8 * c))
            } else {
                fun blend(color: Int, alpha: Int): Int {
                    if (alpha == 255) return color
                    val background = if ((i % spec.width / 8 + i / spec.width / 8) % 2 == 0) 96 else 160
                    var result = 0
                    for (shift in 0..16 step 8) {
                        val part = ((color shr shift and 255) * alpha + background * (255 - alpha)) / 255
                        result = result or (part shl shift)
                    }
                    return result
                }
                rgb = if (mapping.mode == CompareMode.DIFFERENCE) rgb else blend(rgb, value)
                previous = blend(previous, encode(u))
            }
        }
        if (invalid) {
            if (stats.invalid++ == 0) stats.firstInvalid = i
        }
        if (changed) stats.changed++
        pixels[i] = if (invalid && mapping.markInvalid) 0xff00ff else rgb
        if (original != null) original[i] = previous
    }
    if (!histogram) return RenderedTile(now, old, stats)
    val span = stats.high - stats.low
    for (i in pixels.indices) {
        if (i % 8192 == 0) context.ensureActive()
        for (c in 0 until spec.channels) {
            val v = tile.value(i, c)
            if (v.isFinite()) stats.bins[if (span > 0) ((v - stats.low) * 63 / span).toInt().coerceIn(0, 63) else 0]++
        }
    }
    return RenderedTile(now, old, stats)
}
