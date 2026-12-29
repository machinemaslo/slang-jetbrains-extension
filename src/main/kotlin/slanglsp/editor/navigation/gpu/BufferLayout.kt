package slanglsp.editor.navigation.gpu

import java.nio.ByteBuffer
import slanglsp.editor.documentation.LayoutMember
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField

private val widths = mapOf(
    "SByte" to 1, "UByte" to 1, "Half" to 2, "SShort" to 2, "UShort" to 2,
    "Float" to 4, "SInt" to 4, "UInt" to 4, "Double" to 8, "SLong" to 8, "ULong" to 8,
)

private fun BufferField.positions(): List<Int> {
    val size = widths[scalar] ?: return emptyList()
    if (offset < 0 || elements !in 1..64 || rows !in 1..4 || columns !in 1..4 ||
        elements > 1 && arrayStride <= 0 || rows > 1 && columns > 1 && matrixStride <= 0
    ) return emptyList()
    val result = mutableListOf<Int>()
    for (i in 0 until elements) for (r in 0 until rows) for (c in 0 until columns) {
        val delta = when {
            rows == 1 || columns == 1 -> (r + c) * size.toLong()
            rowMajor -> r * matrixStride.toLong() + c * size
            else -> c * matrixStride.toLong() + r * size
        }
        val position = offset + i * arrayStride.toLong() + delta
        if (position !in 0..65536L) return emptyList()
        result.add(position.toInt())
    }
    return result
}

/** Constant blocks may be bound in ranges rounded up to the device's alignment. */
internal fun Binding?.boundLayout(stride: Long, length: Long): BufferLayout? {
    if (this?.kind != "constant") return bufferLayout(this, stride, length)
    if (this.stride !in 1..length) return null
    return bufferLayout(this, 0, this.stride)
}

internal fun bufferLayout(binding: Binding?, descriptorStride: Long, length: Long): BufferLayout? {
    if (binding == null || binding.fields.isEmpty() || binding.fields.size > 128) return null
    val stride = binding.stride.takeIf { it > 0 } ?: descriptorStride
    if (stride !in 1..65536L || descriptorStride > 0 && descriptorStride != stride ||
        length <= 0 || length % stride != 0L
    ) return null
    val used = BooleanArray(stride.toInt())
    val offsets = binding.fields.map { field ->
        val positions = field.positions()
        if (positions.isEmpty()) return null
        val size = widths.getValue(field.scalar)
        for (offset in positions) {
            if (offset + size > stride) return null
            for (byte in offset until offset + size) {
                if (used[byte]) return null
                used[byte] = true
            }
        }
        positions
    }
    return BufferLayout(stride.toInt(), binding.fields, offsets)
}

internal class BufferLayout(
    val stride: Int,
    val fields: List<BufferField>,
    private val positions: List<List<Int>>,
) {
    val fieldOrder by lazy { fields.indices.sortedBy { fields[it].offset } }
    val segments by lazy {
        val owner = IntArray(stride) { -1 }
        for ((index, cells) in positions.withIndex()) {
            val width = widths.getValue(fields[index].scalar)
            for (start in cells) owner.fill(index, start, start + width)
        }
        segments(owner)
    }

    private fun segments(owner: IntArray) = buildList {
        var start = 0
        for (end in 1..stride) {
            if (end < stride && owner[end] == owner[start]) continue
            add(LayoutMember(fields.getOrNull(owner[start])?.name, start.toLong(), (end - start).toLong()))
            start = end
        }
    }

    fun compare(before: ByteArray, after: ByteArray, first: Long) = BufferRecords(this, after, before, first).rows()

    fun decode(bytes: ByteArray, first: Long) = BufferRecords(this, bytes, null, first).rows()

    fun changed(before: ByteBuffer, after: ByteBuffer, record: Int, field: Int): Boolean {
        val size = widths.getValue(fields[field].scalar)
        return positions[field].any { offset ->
            val start = record * stride + offset
            (start until start + size).any { before[it] != after[it] }
        }
    }

    fun field(buffer: ByteBuffer, index: Int, field: Int, limit: Int = -1, row: Int? = null): String {
        val columns = fields[field].columns
        val range = if (row == null) positions[field].indices else row * columns until (row + 1) * columns
        return range.joinToString(", ", limit = limit) { value(buffer, index, field, it) }
    }

    fun value(buffer: ByteBuffer, index: Int, field: Int, component: Int): String {
        val pos = index * stride + positions[field][component]
        return when (fields[field].scalar) {
            "Float" -> buffer.getFloat(pos).toString()
            "Half" -> java.lang.Float.float16ToFloat(buffer.getShort(pos)).toString()
            "Double" -> buffer.getDouble(pos).toString()
            "SByte" -> buffer[pos].toString()
            "UByte" -> buffer[pos].toUByte().toString()
            "SShort" -> buffer.getShort(pos).toString()
            "UShort" -> buffer.getShort(pos).toUShort().toString()
            "SInt" -> buffer.getInt(pos).toString()
            "UInt" -> buffer.getInt(pos).toUInt().toString()
            "SLong" -> buffer.getLong(pos).toString()
            else -> buffer.getLong(pos).toULong().toString()
        }
    }
}
