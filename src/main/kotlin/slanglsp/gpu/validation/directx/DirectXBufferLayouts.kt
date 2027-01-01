package slanglsp.gpu.validation.directx

import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField

internal class DirectXBufferLayouts(
    private val records: Map<String, BufferRecord>,
    private val constants: Map<String, Map<String, Int>>,
) {
    fun record(name: String) = records[name]

    fun constantOffsets(name: String) = constants[name]
}

private val definition = Regex("""(Resource bind info for|cbuffer) (\w+)""")
private val struct = Regex("""struct [\w.]+""")
private val field = Regex("""(float|int|uint)([1-4]?) (\w+);\s*; Offset:\s*(\d+)""")
private val constant = Regex("""(?:(?:column|row)_major )?\w+ (\w+)(?:\[\d+])*;\s*; Offset:\s*(\d+)""")
private val nestedEnd = Regex("""} (\w+);\s*; Offset:\s*(\d+)""")
private val rootEnd = Regex("""} ([\w$]+);\s*; Offset:\s*0 Size:\s*(\d+)""")
private val columns = Regex("""\s+""")

/** Read DXC's reflection comments only. A stripped container has no usable definitions. */
internal fun directXBufferLayouts(dump: String, slangNames: Boolean = false): DirectXBufferLayouts {
    val records = mutableMapOf<String, BufferRecord>()
    val constants = mutableMapOf<String, Map<String, Int>>()
    val layouts = DirectXBufferLayouts(records, constants)
    val lines = dump.lineSequence().dropWhile { it.trimEnd() != "; Buffer Definitions:" }
        .drop(1).takeWhile { it.startsWith(';') }.map { it.substring(1).trim() }
        .filter { it.isNotEmpty() }.take(16385).toList()
    val table = lines.indexOf("Resource Bindings:")
    if (table <= 0 || lines.size > 16384 || lines.any { it.length > 1024 }) return layouts

    val bindings = lines.drop(table + 1).map { it.split(columns) }.groupBy { it.first() }
    val starts = (0 until table).filter { definition.matches(lines[it]) } + table
    val seen = hashSetOf<String>()
    for ((start, end) in starts.zipWithNext()) {
        val (kind, name) = checkNotNull(definition.matchEntire(lines[start])).destructured
        val key = sourceName(name, slangNames) ?: continue
        if (!seen.add(key)) {
            records.remove(key)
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
        if (row[2] != "struct" || size % 4 != 0) continue
        val type = when (row[1] to row[3]) {
            "texture" to "r/o" -> "StructuredBuffer"
            "UAV" to "r/w" -> "RWStructuredBuffer"
            else -> continue
        }
        val binding = Binding(resourceKind = "Buffer", resourceType = type, stride = size.toLong(), fields = layout.fields)
        records[key] = BufferRecord.create(binding) ?: continue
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
    val fields = mutableListOf<BufferField>()

    fun read(resource: String): Int? {
        if (lines.size !in 6..1024 || lines.first() != "{" || lines.last() != "}") return null
        val (root, bytes) = rootEnd.matchEntire(lines[lines.lastIndex - 1])?.destructured ?: return null
        if (root != (if (cbuffer) resource else $$"$Element")) return null
        val size = bytes.toIntOrNull()?.takeIf { it in 1..65536 } ?: return null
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
                val (raw, base) = nestedEnd.matchEntire(lines[index++])?.destructured ?: return false
                if (fields[first].offset != base.toIntOrNull()) return false
                // ConstantBuffer<T> has a single wrapper with the resource's own name.
                if (raw == wrapper && first == 0 && index == lines.lastIndex - 1 && base == "0") continue
                name = sourceName(raw, slangNames) ?: return false
                for (i in first until fields.size) {
                    fields[i] = fields[i].copy(name = "$name.${fields[i].name}")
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

    private fun leaf(line: String): BufferField? {
        if (cbuffer) {
            // Only the base of an array or matrix is explicitly reported.
            val (name, offset) = constant.matchEntire(line)?.destructured ?: return null
            return BufferField(sourceName(name, slangNames) ?: return null, offset.toIntOrNull() ?: return null)
        }
        val (type, width, name, offset) = field.matchEntire(line)?.destructured ?: return null
        val scalar = when (type) {
            "float" -> "Float"
            "int" -> "SInt"
            "uint" -> "UInt"
            else -> return null
        }
        return BufferField(
            sourceName(name, slangNames) ?: return null,
            offset.toIntOrNull() ?: return null,
            scalar,
            columns = width.toIntOrNull() ?: 1,
        )
    }
}
