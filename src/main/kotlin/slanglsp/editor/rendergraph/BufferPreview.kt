package slanglsp.editor.rendergraph

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HexFormat
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.runtime.invalidOffset
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery

/** Constant blocks may be bound in ranges rounded up to the device's alignment. */
internal fun Binding?.boundLayout(stride: Long, length: Long): BufferLayout? {
    if (this?.kind != "constant") return bufferLayout(this, stride, length)
    if (this.stride !in 1..length) return null
    return bufferLayout(this, 0, this.stride)
}

/** The card represents one precise before/after view. Never borrow bytes from a different consumer. */
internal class BufferPreview(val link: FrameEdge, val binding: Binding?, capacity: Long) {
    private val access = link.access
    val start = access.region.offset
    val length = when {
        start !in 0 until capacity || access.region.size !in 0..capacity - start -> 0L
        access.region.size > 0 -> access.region.size
        else -> capacity - start
    }
    val invalidField = binding?.invalidOffset()?.key
    val layout by lazy { if (invalidField == null) binding.boundLayout(access.stride, length) else null }
    val request by lazy {
        if (length <= 0 || access.mode == AccessMode.OTHER || invalidField != null) null else ReplayQuery(
            QueryKind.BUFFER, event = link.operation.event, before = link.from is NodeId.Version,
            resource = access.resource, offset = start, count = layout?.stride ?: minOf(length, 16L).toInt(),
        )
    }

    fun sample(bytes: ByteArray): List<BindingValue> {
        val size = request?.count ?: return emptyList()
        if (bytes.size < size) return emptyList()
        val record = layout ?: return (0 until size step 8).map { offset ->
            BindingValue(HexFormat.ofDelimiter(" ").formatHex(bytes, offset, minOf(size, offset + 8)),
                offset = start + offset)
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val index = if (binding?.kind == "constant") null else 0
        return record.fields.take(3).mapIndexed { i, field ->
            val values = record.field(buffer, 0, i, limit = 4)
            bindingValue(field.name, values, field.offset, field.scalar, index)
        }
    }
}
