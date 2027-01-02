package slanglsp.gpu.validation.cpu

import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.buffers.compiledScalar
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField

private const val MAX_DUMP_BYTES = 1024 * 1024
private const val AST_LAYOUT = "*** Dumping AST Record Layout"
private const val IDENTIFIER = """[A-Za-z_]\w{0,255}"""
private val header = Regex("""0 \| struct ($IDENTIFIER)_0""")
private val sizeLine = Regex("""\| \[sizeof=(\d+), dsize=\d+, align=\d+,""")
private val endLine = Regex("""\| {2}nvsize=\d+, nvalign=\d+]""")
private val globalMember = Regex("""\d+ \| {3}(\S.*) ($IDENTIFIER)_0""")
private val buffer = Regex("""struct ((?:RW)?StructuredBuffer)<struct ($IDENTIFIER)_0>""")
private val member = Regex(
    """(\d+) \| {3}(float|half|double|u?int(?:16|32|64)_t|struct Vector<(float|int|unsigned int), ([1-4])>) ($IDENTIFIER)_0""",
)
private val nested = Regex("""(\d+) \| {3}struct ($IDENTIFIER)_0 ($IDENTIFIER)_0""")
private val fixed = Regex("""(\d+) \| {3}struct FixedArray<(float|unsigned int|int|uint32_t|int32_t), (\d+)> ($IDENTIFIER)_0""")
private val recordsArray = Regex("""(\d+) \| {3}struct FixedArray<struct ($IDENTIFIER)_0, (\d+)> ($IDENTIFIER)_0""")
private val matrix = Regex("""(\d+) \| {3}struct _MatrixStorage_float([2-4])x([2-4])_(Col|Row)Majornatural_0 ($IDENTIFIER)_0""")
private val rowMatrix = Regex("""(\d+) \| {3}struct Matrix<float, ([2-4]), ([2-4])> ($IDENTIFIER)_0""")
private val indentation = Regex("""(\d+) \|( +)(\S.*)""")

private class Layout(val size: Long, val rows: List<String>)

/** Clang can emit just the buffer wrapper, without laying out its pointee or GlobalParams. */
internal fun cppBufferRecords(dump: String): Map<String, BufferRecord> {
    if (dump.length > MAX_DUMP_BYTES || dump.encodeToByteArray().size > MAX_DUMP_BYTES) return emptyMap()
    val layouts = mutableMapOf<String, Layout?>()
    val lines = dump.lineSequence().iterator()
    while (lines.hasNext()) {
        if (lines.next() != AST_LAYOUT || !lines.hasNext()) continue
        val name = header.matchEntire(lines.next().trimStart())?.groupValues?.get(1) ?: continue
        val layout = readLayout(lines) ?: return emptyMap()
        layouts[name] = if (name in layouts) null else layout
    }

    val globals = layouts["GlobalParams"] ?: return emptyMap()
    val records = mutableMapOf<String, BufferRecord>()
    val seen = hashSetOf<String>()
    val elements = mutableMapOf<Pair<String, String>, BufferRecord?>()
    for (row in globals.rows) {
        val (type, name) = globalMember.matchEntire(row)?.destructured ?: continue
        if (!seen.add(name)) {
            records.remove(name)
            continue
        }
        val (kind, element) = buffer.matchEntire(type)?.destructured ?: continue
        val key = element to kind
        if (key !in elements) elements[key] = layouts[element]?.record(kind, layouts)
        records[name] = elements[key] ?: continue
    }
    return records
}

private fun readLayout(lines: Iterator<String>): Layout? {
    val rows = mutableListOf<String>()
    while (lines.hasNext()) {
        val row = lines.next().trimStart()
        if (row.startsWith('|')) {
            val size = sizeLine.matchEntire(row)?.groupValues?.get(1)?.toLongOrNull() ?: return null
            if (!lines.hasNext() || !endLine.matches(lines.next().trimStart())) return null
            return Layout(size, rows)
        }
        if (row.isEmpty() || row == AST_LAYOUT || row.length > 1024 || rows.size >= 1024) return null
        rows.add(row)
    }
    return null
}

/** Clang expands embedded members at absolute offsets, indenting by two spaces per level. */
private fun Layout.flatten(): List<String>? {
    class Parent(val name: String, val start: Int, val offset: Int)
    val parents = mutableListOf<Parent>()
    val result = mutableListOf<String>()
    var detailDepth = 0
    for (row in rows) {
        val (position, spaces, text) = indentation.matchEntire(row)?.destructured ?: return null
        val offset = position.toIntOrNull()?.takeIf { it in 0 until size } ?: return null
        if (spaces.length !in 3..23 || spaces.length % 2 == 0) return null
        val depth = (spaces.length - 3) / 2
        if (depth > parents.size) {
            if (depth > parents.size + detailDepth) return null
            result.add("$position |${spaces.drop(parents.size * 2)}$text")
            continue
        }
        while (parents.size > depth) {
            if (parents.removeLast().start == result.size) return null
        }
        if (parents.any { it.start == result.size && it.offset != offset }) return null
        if ('.' in text) return null
        val normalized = "$position |   $text"
        val child = nested.matchEntire(normalized)
        if (child != null && !matrix.matches(normalized)) {
            if (depth >= 8 || child.groupValues[2].startsWith("_MatrixStorage_")) return null
            parents.add(Parent(child.groupValues[3], result.size, offset))
            detailDepth = 0
            continue
        }
        detailDepth = if (matrix.matches(normalized)) 2 else 1
        val prefix = parents.joinToString("") { "${it.name}." }
        if (prefix.length > 255) return null
        result.add(normalized.substringBeforeLast(' ') + " " + prefix + normalized.substringAfterLast(' '))
    }
    if (parents.any { it.start == result.size }) return null
    return result
}

private fun Layout.record(kind: String, layouts: Map<String, Layout?>): BufferRecord? {
    val fields = fields(layouts) ?: return null
    return BufferRecord.create(Binding(resourceKind = "Buffer", resourceType = kind, stride = size, fields = fields), compiled = true)
}

private fun Layout.fields(layouts: Map<String, Layout?>): List<BufferField>? {
    if (size !in 2..65536L || size % 2 != 0L) return null
    val fields = mutableListOf<BufferField>()
    val lines = (flatten() ?: return null).iterator()
    while (lines.hasNext()) {
        val line = lines.next()
        val path = line.substringAfterLast(' ')
        val prefix = path.substringBeforeLast('.', "").let { if (it.isEmpty()) "" else "$it." }
        val local = line.substringBeforeLast(' ') + " " + path.substringAfterLast('.')
        val records = recordsArray.matchEntire(local)
        if (records != null) {
            val (base, element, count, id) = records.destructured
            val length = count.toIntOrNull()?.takeIf { it in 1..64 } ?: return null
            if (!lines.hasNext() || lines.next() != "$base |     struct ${element}_0[$length] m_data") return null
            // The separate pointee layout establishes sizeof including tail padding.
            // Do not follow recursive or multi-level arrays of records.
            val child = layouts[element] ?: return null
            val members = child.fields(emptyMap()) ?: return null
            if (members.isEmpty() || fields.size + members.size * length > 128 || base.toLong() + length * child.size > size) return null
            for (index in 0 until length) {
                for (field in members) {
                    val name = "$prefix$id[$index].${field.name}"
                    if (name.length > 256) return null
                    fields.add(field.copy(name = name, offset = base.toInt() + index * child.size.toInt() + field.offset))
                }
            }
            continue
        }
        val array = fixed.matchEntire(local)
        if (array != null) {
            val (base, element, count, id) = array.destructured
            val length = count.toIntOrNull()?.takeIf { it in 1..64 } ?: return null
            if (!lines.hasNext() || lines.next() != "$base |     $element[$length] m_data") return null
            val scalar = when (element) {
                "float" -> "Float"
                "int", "int32_t" -> "SInt"
                else -> "UInt"
            }
            fields.add(BufferField(prefix + id, base.toInt(), scalar, elements = length, arrayStride = 4))
            continue
        }
        val rowStorage = rowMatrix.matchEntire(local)
        if (rowStorage != null) {
            val (base, height, columns, id) = rowStorage.destructured
            if (!lines.hasNext() || lines.next() != "$base |     Vector<float, $columns>[$height] rows") return null
            repeat(height.toInt() * columns.toInt()) { i ->
                val name = "$prefix$id[${i / columns.toInt()}][${i % columns.toInt()}]"
                fields.add(BufferField(name, base.toInt() + i * 4, "Float"))
            }
            continue
        }
        val storage = matrix.matchEntire(local)
        if (storage != null) {
            val (base, height, columns, order, id) = storage.destructured
            val lanes = if (order == "Row") columns.toInt() else height.toInt()
            val vectors = if (order == "Row") height.toInt() else columns.toInt()
            val vector = "struct Vector<float, $lanes>"
            if (!lines.hasNext() || lines.next() != "$base |     struct FixedArray<$vector, $vectors> data_0" ||
                !lines.hasNext() || lines.next() != "$base |       $vector[$vectors] m_data"
            ) return null
            repeat(lanes * vectors) { i ->
                val row = if (order == "Row") i / lanes else i % lanes
                val column = if (order == "Row") i % lanes else i / lanes
                fields.add(BufferField("$prefix$id[$row][$column]", base.toInt() + i * 4, "Float"))
            }
            continue
        }
        val (bytes, type, component, width, id) = member.matchEntire(local)?.destructured ?: return null
        val offset = bytes.toIntOrNull() ?: return null
        if (offset >= size || fields.size >= 128 || offset <= (fields.lastOrNull()?.offset ?: -1)) return null
        val scalar = compiledScalar(component.ifEmpty { type }) ?: return null
        val columns = width.toIntOrNull() ?: 1
        if (component.isNotEmpty()) {
            // Clang expands the vector inline, with absolute byte offsets for each component.
            for (lane in 0 until columns) {
                val expected = "${offset + 4 * lane} |     $component ${"xyzw"[lane]}"
                if (!lines.hasNext() || lines.next() != expected) return null
            }
        }
        fields.add(BufferField(prefix + id, offset, scalar, columns = columns))
    }
    if (fields.size > 128) return null
    return fields
}
