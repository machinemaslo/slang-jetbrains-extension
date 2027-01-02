package slanglsp.gpu.validation.directx

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.model.Address
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.buffers.compiledScalar
import slanglsp.gpu.validation.buffers.scalarBytes
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField

internal class DirectXBufferLayouts(
    private val records: Map<String, BufferRecord>,
    private val constants: Map<String, Map<String, Int>>,
    private val addresses: Map<String, Address.Register> = emptyMap(),
) {
    val estimatedBytes: Long get() = records.values.sumOf { it.estimatedBytes } + constants.values.sumOf { 256L * (1 + it.size) }

    fun record(name: String) = records[name]
    fun register(name: String) = addresses[name]

    fun constantOffsets(name: String) = constants[name]
}

private val definition = Regex("""(Resource bind info for|cbuffer) (\w+)""")
private val struct = Regex("""struct [\w.]+""")
private val field = Regex("""(float|half|double|u?int(?:16_t|64_t)?)([1-4]?) (\w+)(?:\[(\d+)])?;\s*; Offset:\s*(\d+)""")
private val matrix = Regex("""(column|row)_major float([2-4])x([2-4]) (\w+)(?:\[(\d+)])?;\s*; Offset:\s*(\d+)""")
private val constant = Regex("""(?:(?:column|row)_major )?\w+ (\w+)(?:\[\d+])*;\s*; Offset:\s*(\d+)""")
private val nestedEnd = Regex("""} (\w+)(?:\[(\d+)];?)?;\s*; Offset:\s*(\d+)""")
private val nextOffset = Regex("""; Offset:\s*(\d+)""")
private val rootEnd = Regex("""} ([\w$]+);\s*; Offset:\s*0 Size:\s*(\d+)""")
private val columns = Regex("""\s+""")
private val register = Regex("""([tu])(\d+)(?:,space(\d+))?""")

private fun address(text: String): Address.Register? {
    val (kind, slot, space) = register.matchEntire(text)?.destructured ?: return null
    return Address.Register(kind.single(), space.ifEmpty { "0" }.toIntOrNull() ?: return null, slot.toIntOrNull() ?: return null, 0)
}

/** Count overlaps without expanding descriptor arrays, including unbounded ranges. */
private fun uniqueRegisters(rows: List<List<String>>): Set<Address.Register> {
    val ranges = rows.mapNotNull { row ->
        if (row.size != 7) return@mapNotNull null
        val start = address(row[5]) ?: return@mapNotNull null
        val count = row.last().toIntOrNull()?.takeIf { it > 0 }
        start to (count?.let { start.index.toLong() + it } ?: Long.MAX_VALUE)
    }
    val unique = mutableSetOf<Address.Register>()
    for (group in ranges.groupBy { it.first.kind to it.first.space }.values) {
        var end = 0L
        for ((start, limit) in group.sortedBy { it.first.index }) {
            if (start.index >= end) unique.add(start) else unique.remove(start)
            end = maxOf(end, limit)
        }
    }
    return unique
}

/** Read DXC's reflection comments only. A stripped container has no usable definitions. */
internal fun directXBufferLayouts(dump: String, slangNames: Boolean = false): DirectXBufferLayouts {
    val records = mutableMapOf<String, BufferRecord>()
    val constants = mutableMapOf<String, Map<String, Int>>()
    val addresses = mutableMapOf<String, Address.Register>()
    val layouts = DirectXBufferLayouts(records, constants, addresses)
    if (dump.length > 1024 * 1024) return layouts
    val lines = dump.lineSequence().dropWhile { it.trimEnd() != "; Buffer Definitions:" }
        .drop(1).takeWhile { it.startsWith(';') }.map { it.substring(1).trim() }
        .filter { it.isNotEmpty() }.take(16385).toList()
    val table = lines.indexOf("Resource Bindings:")
    if (table <= 0 || lines.size > 16384 || lines.any { it.length > 1024 }) return layouts

    val bindings = lines.drop(table + 1).map { it.split(columns) }.groupBy { it.first() }
    val unique = uniqueRegisters(bindings.values.flatten())
    val starts = (0 until table).filter { definition.matches(lines[it]) } + table
    val seen = hashSetOf<String>()
    for ((start, end) in starts.zipWithNext()) {
        ProgressManager.checkCanceled()
        val (kind, name) = checkNotNull(definition.matchEntire(lines[start])).destructured
        val key = sourceName(name, slangNames) ?: continue
        if (!seen.add(key)) {
            records.remove(key)
            addresses.remove(key)
            constants.remove(key)
            continue
        }
        val row = bindings[name]?.singleOrNull() ?: continue
        if (row.size != 7 || row.last() != "1") continue
        val body = lines.subList(start + 1, end)
        val cbuffer = kind == "cbuffer"
        val layout = DefinitionReader(body, cbuffer, slangNames)
        val size = layout.read(name) ?: continue
        if (cbuffer) {
            if (row[1] == "cbuffer") constants[key] = layout.fields.associate { it.name to it.offset }
            continue
        }
        if (row[2] != "struct" || size % 2 != 0) continue
        val type = when (row[1] to row[3]) {
            "texture" to "r/o" -> "StructuredBuffer"
            "UAV" to "r/w" -> "RWStructuredBuffer"
            else -> continue
        }
        val binding = Binding(resourceKind = "Buffer", resourceType = type, stride = size.toLong(), fields = layout.fields)
        val location = address(row[5]) ?: continue
        if (location !in unique || (location.kind == 'u') != (type == "RWStructuredBuffer")) continue
        records[key] = BufferRecord.create(binding, compiled = true) ?: continue
        addresses[key] = location
    }
    return layouts
}

// Slang's HLSL backend appends a suffix even to names already ending in _0.
private fun sourceName(name: String, slangNames: Boolean): String? =
    if (slangNames) name.takeIf { it.endsWith("_0") && it.length > 2 }?.dropLast(2) else name

private class DefinitionReader(
    private val lines: List<String>,
    private val cbuffer: Boolean,
    private val slangNames: Boolean,
) {
    private var index = 0
    private var extent = 0
    val fields = mutableListOf<BufferField>()

    fun read(resource: String): Int? {
        if (lines.size !in 6..1024 || lines.first() != "{" || lines.last() != "}") return null
        val (root, bytes) = rootEnd.matchEntire(lines[lines.lastIndex - 1])?.destructured ?: return null
        if (root != (if (cbuffer) resource else $$"$Element")) return null
        val size = bytes.toIntOrNull()?.takeIf { it in 1..65536 } ?: return null
        extent = size
        index = 1
        if (!members(0, resource.takeIf { cbuffer }) || index != lines.lastIndex - 1) return null
        if (fields.any { it.offset >= size || it.name.length > 256 }) return null
        return size
    }

    // DXC prints absolute offsets inside nested structs and puts the member name after the closing brace.
    private fun members(depth: Int, wrapper: String? = null): Boolean {
        if (depth >= 8 || !struct.matches(lines[index++]) || lines.getOrNull(index++) != "{") return false
        val start = fields.size
        val names = hashSetOf<String>()
        while (index < lines.lastIndex - 1 && !lines[index].startsWith('}')) {
            if (fields.size >= 128) return false
            val first = fields.size
            val name: String
            if (lines[index].startsWith("struct ")) {
                if (!members(depth + 1)) return false
                val (raw, elements, base) = nestedEnd.matchEntire(lines[index++])?.destructured ?: return false
                if (fields[first].offset != base.toIntOrNull()) return false
                if (elements.isNotEmpty()) {
                    if (depth != 0 || cbuffer) return false
                    val count = elements.toIntOrNull()?.takeIf { it in 1..64 } ?: return false
                    val members = fields.subList(first, fields.size).toList()
                    if (first + members.size * count > 128) return false
                    val end = followingOffset() ?: return false
                    val span = end - base.toInt()
                    if (span !in 1..extent || span % count != 0) return false
                    val step = span / count
                    // Require a tightly accounted first element; extra space could be padding
                    // or an unreported wrapper and cannot establish the element stride.
                    val occupied = members.maxOf { field ->
                        field.offset.toLong() + (field.elements - 1L) * field.arrayStride + field.columns * scalarBytes(field.scalar)
                    }
                    if (occupied != base.toLong() + step) return false
                    name = sourceName(raw, slangNames) ?: return false
                    if (!names.add(name)) return false
                    fields.subList(first, fields.size).clear()
                    repeat(count) { slot ->
                        for (field in members) {
                            fields.add(field.copy(name = "$name[$slot].${field.name}", offset = field.offset + step * slot))
                        }
                    }
                    continue
                }
                // ConstantBuffer<T> has a single wrapper with the resource's own name.
                if (raw == wrapper && first == 0 && index == lines.lastIndex - 1 && base == "0") continue
                name = sourceName(raw, slangNames) ?: return false
                for (i in first until fields.size) {
                    fields[i] = fields[i].copy(name = "$name.${fields[i].name}")
                }
            } else if (!cbuffer && matrix.matches(lines[index])) {
                val (order, rows, columns, raw, elements, bytes) = matrix.matchEntire(lines[index++])?.destructured ?: return false
                name = sourceName(raw, slangNames) ?: return false
                val offset = bytes.toIntOrNull()?.takeIf { it in 0..65535 } ?: return false
                val count = elements.ifEmpty { "1" }.toIntOrNull()?.takeIf { it in 1..64 } ?: return false
                val height = rows.toInt()
                val width = columns.toInt()
                if (fields.size + height * width * count > 128 || first > 0 && fields.last().offset >= offset) return false
                // DXC can omit an array suffix on matrices. A larger span is ambiguous.
                if (depth != 0 || followingOffset() != offset + height * width * count * 4) return false
                // Structured buffers use natural scalar alignment, unlike cbuffer registers.
                for (element in 0 until count) {
                    val path = if (elements.isEmpty()) name else "$name[$element]"
                    for (lane in 0 until height * width) {
                        val row = if (order == "row") lane / width else lane % height
                        val column = if (order == "row") lane % width else lane / height
                        val position = offset + (element * height * width + lane) * 4
                        fields.add(BufferField("$path[$row][$column]", position, "Float"))
                    }
                }
            } else {
                val member = leaf(lines[index++]) ?: return false
                name = member.name
                if (first > 0 && fields.last().offset >= member.offset) return false
                fields.add(member)
            }
            if (!names.add(name)) return false
        }
        return fields.size > start
    }

    private fun followingOffset(): Int? {
        if (index == lines.lastIndex - 1) return extent
        return nextOffset.find(lines.getOrNull(index) ?: return null)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 0..extent }
    }

    private fun leaf(line: String): BufferField? {
        if (cbuffer) {
            // Only the base of an array or matrix is explicitly reported.
            val (name, offset) = constant.matchEntire(line)?.destructured ?: return null
            return BufferField(sourceName(name, slangNames) ?: return null, offset.toIntOrNull() ?: return null)
        }
        val (type, width, name, elements, offset) = field.matchEntire(line)?.destructured ?: return null
        val count = elements.ifEmpty { "1" }.toIntOrNull()?.takeIf { it in 1..64 } ?: return null
        val lanes = width.toIntOrNull() ?: 1
        val scalar = compiledScalar(type) ?: return null
        return BufferField(
            sourceName(name, slangNames) ?: return null,
            offset.toIntOrNull() ?: return null,
            scalar,
            columns = lanes, elements = count, arrayStride = if (elements.isEmpty()) 0 else lanes * scalarBytes(scalar),
        )
    }
}
