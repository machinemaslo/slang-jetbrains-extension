package slanglsp.editor.rendergraph

import com.intellij.ui.paint.PaintUtil
import com.intellij.ui.scale.ScaleContext
import com.intellij.util.ui.ImageUtil
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import kotlin.math.abs
import kotlin.math.pow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.Texels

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

/** Frame scans need the same untransformed samples as the viewer, without a display raster. */
internal suspend fun textureStatistics(tile: Texels, prior: Texels?) =
    analyzeTexels(tile, prior, { _, _, _, _ -> }, { _, _ -> })

private suspend inline fun analyzeTexels(
    tile: Texels,
    prior: Texels?,
    channel: (Int, Int, Double, Double) -> Unit,
    pixel: (Int, Boolean) -> Unit,
): Statistics {
    val spec = tile.spec
    require(prior == null || prior.spec == spec)
    val context = currentCoroutineContext()
    val stats = Statistics()
    for (i in 0 until spec.width * spec.height) {
        if (i % 8192 == 0) context.ensureActive()
        var changed = false
        var invalid = false
        for (c in 0 until spec.channels) {
            val v = tile.value(i, c)
            val u = prior?.value(i, c) ?: v
            if (v.isFinite()) {
                stats.minima[c] = minOf(stats.minima[c], v)
                stats.maxima[c] = maxOf(stats.maxima[c], v)
            } else invalid = true
            if (prior != null && u != v) changed = true
            channel(i, c, v, u)
        }
        if (invalid && stats.invalid++ == 0) stats.firstInvalid = i
        if (changed) stats.changed++
        pixel(i, invalid)
    }
    stats.low = stats.minima.min()
    stats.high = stats.maxima.max()
    return stats
}

private fun blend(color: Int, alpha: Int, index: Int, width: Int): Int {
    if (alpha == 255) return color
    val background = if ((index % width / 8 + index / width / 8) % 2 == 0) 96 else 160
    var result = 0
    for (shift in 0..16 step 8) {
        val part = ((color shr shift and 255) * alpha + background * (255 - alpha)) / 255
        result = result or (part shl shift)
    }
    return result
}

internal suspend fun renderTile(tile: Texels, prior: Texels?, mapping: Mapping, histogram: Boolean = true): RenderedTile {
    val spec = tile.spec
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
    var rgb = 0
    var previous = 0
    val stats = analyzeTexels(tile, prior, channel = { i, c, v, u ->
        if ((mapping.channels and (1 shl c)) == 0) return@analyzeTexels
        val value = encode(if (mapping.mode == CompareMode.DIFFERENCE) abs(v - u) else v)
        if (single) {
            rgb = value * 0x010101
            if (original != null) previous = encode(u) * 0x010101
        } else if (c < 3) {
            val shift = 16 - 8 * c
            rgb = rgb or (value shl shift)
            if (original != null) previous = previous or (encode(u) shl shift)
        } else if (mapping.mode != CompareMode.DIFFERENCE) {
            rgb = blend(rgb, value, i, spec.width)
            if (original != null) previous = blend(previous, encode(u), i, spec.width)
        }
    }, pixel = { i, invalid ->
        pixels[i] = if (invalid && mapping.markInvalid) 0xff00ff else rgb
        if (original != null) original[i] = previous
        rgb = 0
        previous = 0
    })
    if (!histogram) return RenderedTile(now, old, stats)
    val context = currentCoroutineContext()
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

internal fun Statistics.invalidPixel(query: ReplayQuery, width: Int): Pair<Int, Int>? {
    if (invalid == 0 || width <= 0) return null
    return query.x + firstInvalid % width * query.step to query.y + firstInvalid / width * query.step
}

internal fun Statistics.summary(query: ReplayQuery, width: Int): String = buildList {
    if (low.isFinite()) add("$low … $high")
    if (constant) add(message("graph.constant"))
    invalidPixel(query, width)?.let { (x, y) ->
        add("NaN/Inf: $invalid ($x, $y)")
    }
}.joinToString(" · ")
