package slanglsp.editor.navigation.gpu

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class BufferRecords(
    val layout: BufferLayout,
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
