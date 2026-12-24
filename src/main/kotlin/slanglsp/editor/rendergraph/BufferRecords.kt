package slanglsp.editor.rendergraph

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HexFormat
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery

/** Read only the fields or matrix rows requested by the current presentation. */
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

    private fun change(before: String?, after: String) = if (before == null || before == after) after else "$before → $after"

    fun field(record: Int, index: Int) =
        change(old?.let { layout.field(it, record, index) }, layout.field(current, record, index))

    fun rows() = List(count) { record ->
        listOf((first + record).toString()) + layout.fields.indices.map { field(record, it) }
    }

    fun components(record: Int, field: Int, start: Int, size: Int) = (start until start + size).joinToString(", ") { i ->
        change(old?.let { layout.value(it, record, field, i) }, layout.value(current, record, field, i))
    }
}

internal class BufferSlice(view: BufferPreview, page: Long, raw: Boolean, compare: Boolean) {
    val layout = view.layout?.takeUnless { raw }
    private val stride = layout?.stride ?: 16
    private val length = if (layout != null && view.binding?.kind == "constant") stride.toLong() else view.length
    private val size = stride * minOf(64, 65536 / stride)
    private val offset = if (length > 0 && page in 0..(length - 1) / size) page * size else length
    val first = offset / stride
    val previous = page > 0
    val next = length - offset > size
    val request = if (offset >= length) null else ReplayQuery(
        QueryKind.BUFFER, event = view.link.operation.event, before = view.link.from is NodeId.Version,
        resource = view.link.access.resource, offset = view.start + offset,
        count = minOf(length - offset, size.toLong()).toInt(),
        compare = layout != null && compare && view.link.from is NodeId.Operation,
    )
}

private val hex = HexFormat.ofDelimiter(" ")

internal fun hexRows(bytes: ByteArray, offset: Long) = (bytes.indices step 16).map { i ->
    listOf("0x${(offset + i).toString(16)}", hex.formatHex(bytes, i, minOf(i + 16, bytes.size)))
}
