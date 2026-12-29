package slanglsp.editor.navigation.gpu

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HexFormat

internal class BufferRecords(
    private val layout: BufferLayout,
    bytes: ByteArray,
    prior: ByteArray?,
    val first: Long,
) {
    init {
        require(bytes.size % layout.stride == 0 && (prior == null || prior.size == bytes.size))
    }

    private val current = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private val old = prior?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
    val count = bytes.size / layout.stride

    fun changed(record: Int, index: Int): Boolean =
        old != null && layout.changed(old, current, record, index)

    private fun change(before: String?, after: String) = if (before == null || before == after) after else "$before → $after"

    fun field(record: Int, index: Int, limit: Int = -1, row: Int? = null): String {
        fun format(buffer: ByteBuffer) = layout.field(buffer, record, index, limit, row)
        return change(old?.let(::format), format(current))
    }

    fun rows() = List(count) { record ->
        listOf((first + record).toString()) + layout.fields.indices.map { field(record, it) }
    }
}

private val hex = HexFormat.ofDelimiter(" ")

internal fun hexRows(bytes: ByteArray, offset: Long) = (bytes.indices step 16).map { i ->
    listOf("0x${(offset + i).toString(16)}", hex.formatHex(bytes, i, minOf(i + 16, bytes.size)))
}
