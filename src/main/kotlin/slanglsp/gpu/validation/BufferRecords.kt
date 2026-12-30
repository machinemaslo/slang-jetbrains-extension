package slanglsp.gpu.validation

import slanglsp.SlangBundle.message
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.Region

/** Index the occupied words only. Padding, including tail padding, never supplies a field. */
internal class BufferRecord private constructor(
    val stride: Long,
    private val fields: Map<String, BufferField>,
    private val words: Map<Long, BufferField>,
) {
    companion object {
        fun create(binding: Binding): BufferRecord? {
            if (binding.resourceKind != "Buffer" || binding.stride !in 1..65536L ||
                binding.resourceType != "StructuredBuffer" && binding.resourceType != "RWStructuredBuffer" ||
                binding.fields.size !in 1..128
            ) return null
            val fields = hashMapOf<String, BufferField>()
            val words = linkedMapOf<Long, BufferField>()
            for (field in binding.fields) {
                if (field.name.isBlank() || fields.put(field.name, field) != null ||
                    field.offset < 0 || field.offset % 4 != 0 ||
                    binding.offsets[field.name]?.let { it != field.offset.toLong() } == true ||
                    field.rows != 1 || field.columns !in 1..4 || field.elements !in 1..64 ||
                    field.elements > 1 && (field.arrayStride < field.columns * 4 || field.arrayStride % 4 != 0) ||
                    field.scalar != "Float" && field.scalar != "SInt" && field.scalar != "UInt"
                ) return null
                for (index in 0 until field.elements) {
                    val start = field.offset + index * field.arrayStride.toLong()
                    if (start + 4 * field.columns > binding.stride) return null
                    for (lane in 0 until field.columns) {
                        if (words.put(start + lane * 4, field) != null) return null
                    }
                }
            }
            return BufferRecord(binding.stride, fields, words)
        }
    }

    private fun field(offset: Long, size: Long): BufferField? {
        val start = offset % stride
        val field = words[start] ?: return null
        val delta = start - field.offset
        val component = if (field.elements == 1) delta else delta % field.arrayStride
        return field.takeIf { component + size <= field.columns * 4 }
    }

    /** The whole element is contracted for explicit links. Captures prove only synchronized ranges. */
    fun difference(reader: BufferRecord, range: Region? = null, origin: Long = 0): BufferDifference? {
        if (range != null) {
            if (range.offset < origin || range.size !in 4..16 || range.size % 4 != 0L) return null
            val offset = range.offset - origin
            val from = field(offset, range.size) ?: return null
            val to = reader.field(offset, range.size) ?: return null
            return difference(reader, from, to)
        }
        for ((offset, to) in reader.words) {
            val from = words[offset] ?: return BufferDifference.Padding(to.name, offset)
            difference(reader, from, to)?.let { return it }
        }
        return null
    }

    private fun difference(reader: BufferRecord, from: BufferField, to: BufferField): BufferDifference? {
        val original = fields[to.name]
        return when {
            stride != reader.stride -> BufferDifference.Stride(stride, reader.stride)
            from.scalar != to.scalar -> BufferDifference.Type(from, to)
            original != null && original.offset != to.offset -> BufferDifference.Offset(original, to, from.name)
            else -> null
        }
    }
}

internal sealed interface BufferDifference {
    class Stride(val writer: Long, val reader: Long) : BufferDifference
    class Type(val writer: BufferField, val reader: BufferField) : BufferDifference
    class Offset(val writer: BufferField, val reader: BufferField, val actual: String) : BufferDifference
    class Padding(val field: String, val offset: Long) : BufferDifference
}

internal fun shaderType(scalar: String, columns: Int): String {
    val type = when (scalar) {
        "Float" -> "float"
        "SInt" -> "int"
        "UInt" -> "uint"
        else -> scalar
    }
    return if (columns == 1) type else "$type$columns"
}

internal fun BufferDifference.description() = when (this) {
    is BufferDifference.Stride -> message("gpu.bufferPair.stride", writer.toString(), reader.toString())
    is BufferDifference.Type -> message(
        "gpu.bufferPair.type", writer.name, shaderType(writer.scalar, writer.columns),
        reader.name, shaderType(reader.scalar, reader.columns),
    )
    is BufferDifference.Offset -> message(
        "gpu.bufferPair.offset", reader.name, writer.offset.toString(), reader.offset.toString(), actual,
    )
    is BufferDifference.Padding -> message("gpu.bufferPair.padding", field, offset.toString())
}
