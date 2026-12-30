package slanglsp.gpu.validation.directx

import java.nio.ByteBuffer

internal class DirectXDescriptorConflict(
    val address: String,
    val provided: String,
    val required: String,
)

internal class DirectXDescriptor(
    val register: Char,
    val space: Int,
    val indices: IntRange,
    val type: String,
)

private val namespaceOrder = compareBy(DirectXDescriptor::register, DirectXDescriptor::space)

internal fun DirectXInterface.descriptorConflict(consumer: DirectXInterface): DirectXDescriptorConflict? {
    if (!vertex || consumer.vertex || !dxil || !consumer.dxil) return null

    // Both lists are sorted and disjoint within each stage. A longer array alone
    // is compatible; compare only slots actually covered by both declarations.
    var i = 0
    var j = 0
    while (i < descriptors.size && j < consumer.descriptors.size) {
        val output = descriptors[i]
        val input = consumer.descriptors[j]
        val order = namespaceOrder.compare(output, input)
        val index = maxOf(output.indices.first, input.indices.first)
        if (order == 0 && index in output.indices && index in input.indices && output.type != input.type) {
            return DirectXDescriptorConflict(
                "${output.register}$index, space${output.space}", output.type, input.type,
            )
        }
        when {
            order < 0 -> i++
            order > 0 -> j++
            output.indices.last <= input.indices.last -> i++
            else -> j++
        }
    }
    return null
}

// DXC DxilPipelineStateValidation.h: PSVRuntimeInfo2/3/4 and PSVResourceBindInfo1.
// Earlier resource records omit the view kind. Unknown versions, aliases and
// unbounded ranges invalidate only the descriptor evidence.
internal fun ByteBuffer.descriptors(vertex: Boolean): List<DirectXDescriptor>? {
    if (limit() < 4) return null
    val runtimeSize = getInt(0)
    if (runtimeSize != 48 && runtimeSize != 52 && runtimeSize != 60) return null
    val start = 4 + runtimeSize + 8
    if (start > limit() || get(28).toInt() != (if (vertex) 1 else 0)) return null
    val count = getInt(start - 8)
    if (count !in 1..4096 || getInt(start - 4) != 24 || !hasCompleteTables(start + 24 * count)) return null

    val bindings = ArrayList<DirectXDescriptor>(count)
    for (i in 0 until count) {
        val offset = start + 24 * i
        val category = getInt(offset)
        val space = getInt(offset + 4)
        val first = getInt(offset + 8)
        val last = getInt(offset + 12)
        val kind = getInt(offset + 16)
        if (space < 0 || first < 0 || last < first || getInt(offset + 20) != 0) return null
        val register = when (category) {
            1 -> 's'
            2 -> 'b'
            in 3..5 -> 't'
            in 6..8 -> 'u'
            else -> return null
        }
        val type = when {
            category == 1 && kind == 14 -> "Sampler"
            category == 2 && kind == 13 -> "ConstantBuffer"
            category == 3 && kind in 1..10 -> typedViews[kind - 1]
            category == 6 && kind in writableViews -> "RW${typedViews[kind - 1]}"
            category == 4 && kind == 11 -> "ByteAddressBuffer"
            category == 7 && kind == 11 -> "RWByteAddressBuffer"
            category == 5 && kind == 12 -> "StructuredBuffer"
            category == 8 && kind == 12 -> "RWStructuredBuffer"
            else -> return null
        }
        bindings.add(DirectXDescriptor(register, space, first..last, type))
    }
    bindings.sortWith(namespaceOrder.thenBy { it.indices.first })
    for (i in 1 until count) {
        val previous = bindings[i - 1]
        val current = bindings[i]
        if (namespaceOrder.compare(previous, current) == 0 && current.indices.first in previous.indices) return null
    }
    return bindings
}

private val typedViews = listOf(
    "Texture1D", "Texture2D", "Texture2DMS", "Texture3D", "TextureCube",
    "Texture1DArray", "Texture2DArray", "Texture2DMSArray", "TextureCubeArray", "Buffer",
)
private val writableViews = setOf(1, 2, 4, 6, 7, 10)

// Check the remaining table extents so a truncated part cannot supply evidence.
private fun ByteBuffer.hasCompleteTables(offset: Int): Boolean {
    if (offset > limit() - 8) return false
    val strings = getInt(offset)
    if (strings !in 0..(limit() - offset - 8) || strings % 4 != 0) return false
    val indices = getInt(offset + 4 + strings)
    val start = offset + 8 + strings
    if (indices !in 0..(limit() - start) / 4) return false
    val signature = start + indices * 4
    val elements = get(32).toUByte().toInt() + get(33).toUByte().toInt()
    if (elements == 0 || signature > limit() - 4 || getInt(signature) != 16) return false
    val inputs = get(35).toInt()
    val outputs = get(36).toInt()
    val viewId = get(29).toInt()
    if (inputs !in 0..32 || outputs !in 0..32 || viewId !in 0..1) return false
    val maskBytes = (outputs + 7) / 8 * 4
    return signature + 4 + elements * 16 + (inputs * 4 + viewId) * maskBytes == limit()
}
