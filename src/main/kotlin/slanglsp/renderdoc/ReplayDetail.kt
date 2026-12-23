package slanglsp.renderdoc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.math.pow

internal enum class QueryKind { TEXELS, PICK, HISTORY, BUFFER, PIPELINE, COUNTERS, MEASURE }

internal data class ReplayQuery(
    val kind: QueryKind,
    val image: ImageRequest? = null,
    val event: Long = 0,
    val before: Boolean = false,
    val resource: String = "",
    val offset: Long = 0,
    val count: Int = 0,
    val x: Int = 0,
    val y: Int = 0,
    val step: Int = 1,
    val compare: Boolean = false,
    val counter: Long = 0,
    val fingerprint: Boolean = false,
)

internal data class ReplayRow(val event: Long, val cells: List<String>)

internal enum class PipelineGroup { STATE, RASTER, DEPTH, BLEND, TARGETS, LAYOUT, BINDINGS, CONSTANTS }

internal data class PipelineProperty(val group: PipelineGroup, val label: String, val values: List<String>)

internal data class Dimensions(val x: Long, val y: Long, val z: Long) {
    override fun toString() = "$x × $y × $z"

    fun invocations(threads: Dimensions?): Long? {
        if (threads == null || threads.x <= 0 || threads.y <= 0 || threads.z <= 0) return null
        val factors = listOf(x, y, z, threads.x, threads.y, threads.z)
        if (factors.any { it < 0 }) return null
        if (0L in factors) return 0
        return try {
            factors.fold(1L, Math::multiplyExact)
        } catch (_: ArithmeticException) {
            null
        }
    }
}

internal class BufferPage(val bytes: ByteArray, val priorBytes: ByteArray?)

internal data class ReplayData(
    val rows: List<ReplayRow>,
    val tile: Texels? = null,
    val prior: Texels? = null,
    val page: BufferPage? = null,
    val device: String = "",
    val properties: List<PipelineProperty> = emptyList(),
    val groups: Dimensions? = null,
    val threads: Dimensions? = null,
    val sliceDigest: String? = null,
)

internal fun readBlock(file: Path, size: Int, limit: Int): ByteArray {
    if (size !in 1..limit || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != size.toLong()) {
        throw RenderDocException(Failure.PROTOCOL, "payload")
    }
    return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { stream ->
        stream.readNBytes(size).also { if (it.size != size) throw RenderDocException(Failure.PROTOCOL) }
    }
}

internal data class TileSpec(
    val width: Int,
    val height: Int,
    val channels: Int,
    val bytes: Int,
    val component: String,
    val bgra: Boolean = false,
) {
    fun read(file: Path): Texels {
        if (width !in 1..1024 || height !in 1..1024 || channels !in 1..4 || bytes !in setOf(1, 2, 4) ||
            component !in setOf("Float", "SInt", "UInt", "UNorm", "SNorm", "UNormSRGB", "Depth") ||
            component == "Float" && bytes == 1 || component == "UNormSRGB" && bytes != 1
        ) throw RenderDocException(Failure.PROTOCOL, "tile")
        return Texels(this, readBlock(file, width * height * channels * bytes, 16 * 1024 * 1024))
    }
}

private val normalized = DoubleArray(256) { it / 255.0 }
private val linear = DoubleArray(256) {
    val v = normalized[it]
    if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
}

/** Source values are kept independent of display transforms, with exact 32-bit integer conversion. */
internal class Texels(val spec: TileSpec, data: ByteArray) {
    private val raw = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private val max = (1L shl (spec.bytes * 8)) - 1
    private val byteColors = when {
        spec.bytes != 1 -> null
        spec.component == "UNorm" -> normalized
        spec.component == "UNormSRGB" -> linear
        else -> null
    }

    fun value(index: Int, channel: Int): Double {
        if (channel >= spec.channels) return if (channel == 3) 1.0 else 0.0
        val slot = if (spec.bgra && spec.channels >= 3 && channel < 3) 2 - channel else channel
        val pos = (index * spec.channels + slot) * spec.bytes
        if (byteColors != null) {
            val table = if (channel == 3) normalized else byteColors
            return table[raw.get(pos).toInt() and 255]
        }
        if (spec.component == "Float" || spec.component == "Depth" && spec.bytes == 4) {
            return if (spec.bytes == 2) java.lang.Float.float16ToFloat(raw.getShort(pos)).toDouble()
            else raw.getFloat(pos).toDouble()
        }
        val signed = when (spec.bytes) {
            1 -> raw.get(pos).toLong()
            2 -> raw.getShort(pos).toLong()
            else -> raw.getInt(pos).toLong()
        }
        val unsigned = (signed and max).toDouble()
        return when (spec.component) {
            "UInt" -> unsigned
            "SInt" -> signed.toDouble()
            "SNorm" -> maxOf(-1.0, signed.toDouble() / (max shr 1))
            else -> unsigned / max
        }
    }
}
