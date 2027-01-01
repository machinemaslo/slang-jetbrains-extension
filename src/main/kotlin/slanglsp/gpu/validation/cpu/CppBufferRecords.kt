package slanglsp.gpu.validation.cpu

import slanglsp.gpu.validation.buffers.BufferRecord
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
    """(\d+) \| {3}(float|int32_t|uint32_t|struct Vector<(float|int|unsigned int), ([1-4])>) ($IDENTIFIER)_0""",
)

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
    val elements = mutableMapOf<String, BufferRecord?>()
    for (row in globals.rows) {
        val (type, name) = globalMember.matchEntire(row)?.destructured ?: continue
        if (!seen.add(name)) {
            records.remove(name)
            continue
        }
        val (kind, element) = buffer.matchEntire(type)?.destructured ?: continue
        if (element !in elements) elements[element] = layouts[element]?.record(kind)
        records[name] = elements[element] ?: continue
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

private fun Layout.record(kind: String): BufferRecord? {
    if (size !in 4..65536L || size % 4 != 0L) return null
    val fields = mutableListOf<BufferField>()
    val lines = rows.iterator()
    while (lines.hasNext()) {
        val (bytes, type, component, width, name) = member.matchEntire(lines.next())?.destructured ?: return null
        val offset = bytes.toIntOrNull() ?: return null
        if (offset >= size || fields.size >= 128 || offset <= (fields.lastOrNull()?.offset ?: -1)) return null
        val scalar = when (component.ifEmpty { type }) {
            "float" -> "Float"
            "int32_t", "int" -> "SInt"
            "uint32_t", "unsigned int" -> "UInt"
            else -> return null
        }
        val columns = width.toIntOrNull() ?: 1
        if (component.isNotEmpty()) {
            // Clang expands the vector inline, with absolute byte offsets for each component.
            for (lane in 0 until columns) {
                val expected = "${offset + 4 * lane} |     $component ${"xyzw"[lane]}"
                if (!lines.hasNext() || lines.next() != expected) return null
            }
        }
        fields.add(BufferField(name, offset, scalar, columns = columns))
    }
    return BufferRecord.create(Binding(resourceKind = "Buffer", resourceType = kind, stride = size, fields = fields))
}
