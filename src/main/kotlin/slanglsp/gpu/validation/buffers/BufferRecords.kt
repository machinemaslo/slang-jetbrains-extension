package slanglsp.gpu.validation.buffers

import slanglsp.SlangBundle.message
import slanglsp.gpu.validation.shaderType
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.Region

internal fun scalarBytes(scalar: String): Int = when (scalar) {
    "Half", "SShort", "UShort" -> 2
    "Float", "SInt", "UInt" -> 4
    "Double", "SLong", "ULong" -> 8
    else -> 0
}

internal fun compiledScalar(type: String): String? = when (type) {
    "half" -> "Half"
    "int16_t" -> "SShort"
    "uint16_t" -> "UShort"
    "float" -> "Float"
    "int", "int32_t" -> "SInt"
    "uint", "unsigned int", "uint32_t" -> "UInt"
    "double" -> "Double"
    "int64_t" -> "SLong"
    "uint64_t" -> "ULong"
    else -> null
}

/** Index the occupied words only. Padding, including tail padding, never supplies a field. */
internal class BufferRecord private constructor(
    val stride: Long,
    val resourceType: String,
    private val fields: Map<String, BufferField>,
    private val words: Map<Long, BufferField>,
    private val unit: Int,
) {
    companion object {
        fun create(binding: Binding, compiled: Boolean = false): BufferRecord? {
            if (binding.resourceKind != "Buffer" || binding.stride !in 1..65536L ||
                binding.resourceType != "StructuredBuffer" && binding.resourceType != "RWStructuredBuffer" ||
                binding.fields.size !in 1..128
            ) return null
            val fields = linkedMapOf<String, BufferField>()
            val words = linkedMapOf<Long, BufferField>()
            val unit = if (compiled && binding.fields.any { scalarBytes(it.scalar) != 4 }) 2 else 4
            for (field in binding.fields) {
                val width = scalarBytes(field.scalar)
                if (width == 0 || !compiled && width != 4 || compiled && binding.stride % width != 0L) return null
                if (field.name.isBlank() || fields.put(field.name, field) != null ||
                    field.offset < 0 || field.offset % width != 0 ||
                    binding.offsets[field.name]?.let { it != field.offset.toLong() } == true ||
                    field.rows != 1 || field.columns !in 1..4 || field.elements !in 1..64 ||
                    field.elements > 1 && (field.arrayStride < field.columns * width || field.arrayStride % width != 0)
                ) return null
                for (index in 0 until field.elements) {
                    val start = field.offset + index * field.arrayStride.toLong()
                    if (start + width * field.columns > binding.stride) return null
                    for (byte in 0 until field.columns * width step unit) {
                        if (words.put(start + byte, field) != null) return null
                    }
                }
            }
            return BufferRecord(binding.stride, binding.resourceType, fields, words, unit)
        }
    }

    fun offsets() = fields.mapValues { it.value.offset.toLong() }

    val occupiedExtent: Long = words.keys.max() + unit
    val occupiedBytes: Long = words.size.toLong() * unit
    val memberCount: Int get() = fields.size

    fun member(name: String, type: String, elements: Int = 1): BufferField? = fields[name]?.takeIf {
        it.elements == elements && shaderType(it.scalar, it.columns) == type
    }

    val estimatedBytes: Long = 256L + words.size * 96L + fields.values.sumOf { 256L + it.name.length * 2L }

    /** Compare only matching logical records. A different field set may indicate target-specific source. */
    fun layoutChange(other: BufferRecord): LayoutChange? {
        if (resourceType != other.resourceType || fields.keys != other.fields.keys) return null
        val changes = mutableListOf<String>()
        for ((name, field) in fields) {
            val peer = other.fields.getValue(name)
            if (field.scalar != peer.scalar || field.columns != peer.columns || field.elements != peer.elements) return null
            if (field.offset != peer.offset) changes.add(name)
            if (field.elements > 1 && field.arrayStride != peer.arrayStride) {
                val index = (1 until field.elements).firstOrNull {
                    field.offset + it * field.arrayStride != peer.offset + it * peer.arrayStride
                }
                if (index != null) changes.add("$name[$index]")
            }
        }
        if (stride == other.stride && changes.isEmpty()) return null
        return LayoutChange(other.stride.takeIf { it != stride }, changes)
    }

    fun fieldOffset(path: String): Int? {
        fields[path]?.let { return it.offset }
        // Matrix components and record arrays already have flattened names. Scalar/vector arrays retain a stride.
        if (!path.endsWith(']')) return null
        val field = fields[path.substringBeforeLast('[')] ?: return null
        val index = path.substringAfterLast('[').dropLast(1).toIntOrNull() ?: return null
        if (field.arrayStride <= 0 || index !in 0 until field.elements) return null
        return field.offset + field.arrayStride * index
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
        // Capture ranges and their provenance currently establish 32-bit words only.
        if (unit != 4 || reader.unit != 4) return null
        if (range != null) {
            if (range.offset < origin || range.size !in 4..16 || range.size % 4 != 0L) return null
            val offset = range.offset - origin
            val from = field(offset, range.size) ?: return null
            val to = reader.field(offset, range.size) ?: return null
            return difference(reader, from, to, offset % reader.stride)
        }
        for ((offset, to) in reader.words) {
            val from = words[offset] ?: return BufferDifference.Padding(to.name, offset)
            difference(reader, from, to, offset)?.let { return it }
        }
        return null
    }

    private fun difference(reader: BufferRecord, from: BufferField, to: BufferField, offset: Long): BufferDifference? {
        if (stride != reader.stride) return BufferDifference.Stride(stride, reader.stride)
        if (from.scalar != to.scalar) return BufferDifference.Type(from, to)
        val original = fields[to.name] ?: return null
        if (original.offset != to.offset) return BufferDifference.Offset(original, to, from.name)
        if (to.elements == 1 || original.arrayStride == to.arrayStride) return null

        // A different stride can land on another occupied word of the same scalar type.
        val index = (offset.toInt() - to.offset) / to.arrayStride
        if (index == 0 || index >= original.elements) return null
        val actual = if (from.elements == 1) from.name else {
            "${from.name}[${(offset.toInt() - from.offset) / from.arrayStride}]"
        }
        return BufferDifference.Offset(original.element(index), to.element(index), actual)
    }

    private fun BufferField.element(index: Int) =
        copy(name = "$name[$index]", offset = offset + index * arrayStride, elements = 1, arrayStride = 0)
}

internal class LayoutChange(val stride: Long?, val fields: List<String>) {
    val field: String? get() = fields.firstOrNull()
}

internal sealed interface BufferDifference {
    class Stride(val writer: Long, val reader: Long) : BufferDifference
    class Type(val writer: BufferField, val reader: BufferField) : BufferDifference
    class Offset(val writer: BufferField, val reader: BufferField, val actual: String) : BufferDifference
    class Padding(val field: String, val offset: Long) : BufferDifference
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
