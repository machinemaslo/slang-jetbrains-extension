package slanglsp.gpu.validation.directx

import java.nio.ByteBuffer
import java.nio.ByteOrder
import slanglsp.gpu.validation.MAX_INTERFACE_BYTES

internal class DirectXConflict(
    val semantic: String,
    val index: Int,
    val provided: String?,
    val required: String,
)

internal class DirectXInterface(
    val vertex: Boolean,
    val dxil: Boolean,
    val fields: Map<Pair<String, Int>, Components>,
    val descriptors: List<DirectXDescriptor>,
    private val model: Int? = null,
) {
    /** Compare the checked program token with the selected model, without assuming device support. */
    fun higherProfile(selected: String): String? {
        val emitted = model ?: return null
        if (selected.length != 6 || !selected.startsWith("sm_") || selected[4] != '_') return null
        val major = selected[3].digitToIntOrNull() ?: return null
        val minor = selected[5].digitToIntOrNull() ?: return null
        if (emitted <= major * 16 + minor) return null
        return "sm_${emitted shr 4}_${emitted and 15}"
    }

    internal class Components(val type: Scalar, val mask: Int, val used: Int) {
        fun describe() = "${type.label}.${"xyzw".filterIndexed { index, _ -> used and (1 shl index) != 0 }}"
    }
}

internal enum class Scalar(val label: String, val family: String) {
    UINT("uint", "uint"),
    INT("int", "int"),
    FLOAT("float", "float"),
    UINT16("uint16_t", "uint"),
    INT16("int16_t", "int"),
    FLOAT16("float16_t", "float"),
    MIN_UINT("min16uint", "uint"),
    MIN_INT("min16int", "int"),
    MIN_FLOAT("min16float", "float"),
}

internal fun DirectXInterface.firstConflict(consumer: DirectXInterface): DirectXConflict? {
    if (!vertex || consumer.vertex || dxil != consumer.dxil) return null
    for ((key, input) in consumer.fields) {
        if (input.used == 0) continue
        val output = fields[key]
        // Precision alone does not establish an incompatible linkage.
        if (output != null && output.type.family == input.type.family) {
            // Different packing origins would require reasoning about register remapping.
            if (output.mask.countTrailingZeroBits() != input.mask.countTrailingZeroBits()) continue
            if (output.used and input.used == input.used) continue
        }
        val provided = output?.takeIf { it.used != 0 }?.describe()
        return DirectXConflict(key.first, key.second, provided, input.describe())
    }
    return null
}

/** Keep optional DXIL resource evidence independent of interstage signature validation. */
internal fun directXInterface(bytes: ByteArray, stage: String): DirectXInterface? {
    val vertex = when (stage) {
        "vertex" -> true
        "fragment", "pixel" -> false
        else -> return null
    }
    if (bytes.size !in 32..MAX_INTERFACE_BYTES || bytes.size % 4 != 0) return null
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (data.tag(0) != "DXBC" || data.getInt(20) != 1 || data.getInt(24) != bytes.size) return null
    val count = data.getInt(28)
    if (count !in 2..64 || 32 + count * 4 > bytes.size) return null

    var end = 32 + count * 4
    var program: String? = null
    var shaderModel = 0
    val features = mutableListOf<ByteBuffer>()
    var signature: String? = null
    var payload: ByteBuffer? = null
    val validationParts = mutableListOf<ByteBuffer>()
    val prefix = if (vertex) "OSG" else "ISG"
    for (i in 0 until count) {
        val offset = data.getInt(32 + i * 4)
        if (offset != end || offset > bytes.size - 8) return null
        val size = data.getInt(offset + 4)
        if (size !in 0..(bytes.size - offset - 8)) return null
        end = offset + 8 + size
        val tag = data.tag(offset)
        val part = data.slice(offset + 8, size).order(ByteOrder.LITTLE_ENDIAN)
        when {
            tag == "SFI0" -> features.add(part)
            tag == "PSV0" -> validationParts.add(part)
            tag == "DXIL" || tag == "SHDR" || tag == "SHEX" -> {
                if (program != null || !part.matchesProgram(tag, if (vertex) 1 else 0)) return null
                program = tag
                shaderModel = part.getInt(0) and 0xffff
            }
            tag.startsWith(prefix) -> {
                if (signature != null) return null
                signature = tag
                payload = part
            }
        }
    }
    if (end != bytes.size || program == null) return null
    val dxil = program == "DXIL"
    val stride = when {
        dxil && signature == "${prefix}1" -> 32
        !dxil && signature == "${prefix}N" -> 24
        program == "SHEX" && signature == "OSG5" -> 28
        else -> return null
    }
    val flags = features.singleOrNull()?.takeIf { it.limit() == 8 }?.getInt(0) ?: 0
    val precision = when (flags and (NATIVE_16_BIT or MINIMUM_PRECISION)) {
        NATIVE_16_BIT if shaderModel >= 0x62 -> NATIVE_16_BIT
        MINIMUM_PRECISION if dxil -> MINIMUM_PRECISION
        else -> 0
    }
    val fields = payload?.signatureFields(stride, vertex, precision) ?: return null
    val descriptors = if (dxil) validationParts.singleOrNull()?.descriptors(vertex) else null
    return DirectXInterface(vertex, dxil, fields, descriptors.orEmpty(), shaderModel)
}

// DXC DxilShaderFlags: SFI0 distinguishes native 16-bit types from minimum
// precision. Both use signature component codes 4..6, in uint/int/float order.
private const val NATIVE_16_BIT = 0x40000
private const val MINIMUM_PRECISION = 0x10

private fun scalar(component: Int, minimum: Int, precision: Int): Scalar? = when {
    minimum == 0 && component == 1 -> Scalar.UINT
    minimum == 0 && component == 2 -> Scalar.INT
    minimum == 0 && component == 3 -> Scalar.FLOAT
    minimum == 0 && precision == NATIVE_16_BIT -> when (component) {
        4 -> Scalar.UINT16
        5 -> Scalar.INT16
        6 -> Scalar.FLOAT16
        else -> null
    }
    precision == MINIMUM_PRECISION -> when (component) {
        4 if minimum == 5 -> Scalar.MIN_UINT
        5 if minimum == 4 -> Scalar.MIN_INT
        6 if minimum == 1 -> Scalar.MIN_FLOAT
        else -> null
    }
    else -> null
}

private fun ByteBuffer.tag(offset: Int) = String(array(), arrayOffset() + offset, 4, Charsets.US_ASCII)

private fun ByteBuffer.matchesProgram(tag: String, stage: Int): Boolean {
    if (limit() < 12 || limit() % 4 != 0 || getInt(4) != limit() / 4) return false
    val version = getInt(0)
    if (version ushr 16 != stage) return false
    val model = version and 0xffff
    return when (tag) {
        "SHDR" -> model in 0x40..0x41
        "SHEX" -> model in 0x50..0x51
        else -> model in 0x60..0x69 && limit() >= 28 && tag(8) == "DXIL" &&
            getInt(12) in 0x100..0x109 && getInt(16) == 16 &&
            getInt(20) == limit() - 24 && getInt(24) == 0xDEC04342.toInt()
    }
}

/** PSVRuntimeInfo2 and later carry NumThreads. Require a single compute program and matching PSV stage. */
internal fun computeThreads(bytes: ByteArray): Triple<Int, Int, Int>? {
    if (bytes.size !in 32..MAX_INTERFACE_BYTES || bytes.size % 4 != 0) return null
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (data.tag(0) != "DXBC" || data.getInt(20) != 1 || data.getInt(24) != bytes.size) return null
    val count = data.getInt(28)
    if (count !in 2..64 || 32 + count * 4 > bytes.size) return null
    var end = 32 + count * 4
    var program = false
    var threads: Triple<Int, Int, Int>? = null
    for (i in 0 until count) {
        val offset = data.getInt(32 + 4 * i)
        if (offset != end || offset > bytes.size - 8) return null
        val length = data.getInt(offset + 4)
        if (length !in 0..(bytes.size - offset - 8)) return null
        end = offset + 8 + length
        val part = data.slice(offset + 8, length).order(ByteOrder.LITTLE_ENDIAN)
        when (data.tag(offset)) {
            "SHDR", "SHEX" -> return null
            "DXIL" -> {
                if (program || !part.matchesProgram("DXIL", 5)) return null
                program = true
            }
            "PSV0" -> {
                if (threads != null || length < 56 || part.getInt(0) !in setOf(48, 52, 56, 60) ||
                    part.getInt(0) > length - 8 || part.get(28).toInt() != 5
                ) return null
                val x = part.getInt(40)
                val y = part.getInt(44)
                val z = part.getInt(48)
                if (x !in 1..1024 || y !in 1..1024 || z !in 1..64 || x * y * z > 1024) return null
                threads = Triple(x, y, z)
            }
        }
    }
    return threads.takeIf { program && end == bytes.size }
}

// LLVM BinaryFormat/DXContainer.h: ProgramSignatureHeader and ProgramSignatureElement.
// SGN omits stream and minimum precision; OSG5 omits only minimum precision.
private fun ByteBuffer.signatureFields(
    stride: Int,
    vertex: Boolean,
    precision: Int,
): Map<Pair<String, Int>, DirectXInterface.Components>? {
    if (limit() < 8 || getInt(4) != 8) return null
    val count = getInt(0)
    // DXC emits an empty ISG1 for pixel shaders with no inputs.
    if (!vertex && stride == 32 && count == 0 && limit() == 8) return emptyMap()
    if (count !in 1..128 || 8 + count * stride > limit()) return null
    val strings = 8 + count * stride
    val occupied = IntArray(32)
    val fields = linkedMapOf<Pair<String, Int>, DirectXInterface.Components>()
    for (i in 0 until count) {
        val start = 8 + i * stride
        if (stride > 24 && getInt(start) != 0) return null
        val minimum = if (stride == 32) getInt(start + 28) else 0
        val base = if (stride == 24) start else start + 4
        val offset = getInt(base)
        if (offset !in strings until limit()) return null
        val name = semantic(offset) ?: return null
        val index = getInt(base + 4)
        val system = getInt(base + 8)
        val row = getInt(base + 16)
        val masks = getInt(base + 20)
        val mask = masks and 255
        val exclusive = masks ushr 8
        if (index < 0 || mask !in 1..15 || exclusive > 15) return null
        if (row in occupied.indices) {
            if (occupied[row] and mask != 0) return null
            occupied[row] = occupied[row] or mask
        } else if (row != -1 || !name.startsWith("SV_")) {
            return null
        }
        if (name.startsWith("SV_")) {
            if (minimum != 0) return null
            continue
        }
        if (system != 0 || (!vertex && (exclusive and mask) != exclusive)) return null
        val type = scalar(getInt(base + 12), minimum, precision) ?: return null
        // Output ExclusiveMask marks never-written lanes; input ExclusiveMask marks reads.
        val used = if (vertex) mask and exclusive.inv() else exclusive
        val field = DirectXInterface.Components(type, mask, used)
        if (fields.put(name to index, field) != null) return null
    }
    return fields
}

private fun ByteBuffer.semantic(offset: Int): String? {
    for (i in offset until minOf(offset + 257, limit())) {
        val c = get(i).toInt().toChar()
        if (c == '\u0000' && i > offset) {
            return String(array(), arrayOffset() + offset, i - offset, Charsets.US_ASCII).uppercase()
        }
        if (c !in 'a'..'z' && c !in 'A'..'Z' && c != '_' && !(i > offset && c in '0'..'9')) return null
    }
    return null
}
