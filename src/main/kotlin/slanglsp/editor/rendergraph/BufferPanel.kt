package slanglsp.editor.rendergraph

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HexFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery

private val widths = mapOf(
    "SByte" to 1, "UByte" to 1, "Half" to 2, "SShort" to 2, "UShort" to 2,
    "Float" to 4, "SInt" to 4, "UInt" to 4, "Double" to 8, "SLong" to 8, "ULong" to 8,
)

private fun BufferField.positions(): List<Int> {
    val size = widths[scalar] ?: return emptyList()
    if (offset < 0 || elements !in 1..64 || rows !in 1..4 || columns !in 1..4 ||
        elements > 1 && arrayStride <= 0 || rows > 1 && columns > 1 && matrixStride <= 0
    ) return emptyList()
    val result = mutableListOf<Int>()
    for (i in 0 until elements) for (r in 0 until rows) for (c in 0 until columns) {
        val delta = when {
            rows == 1 || columns == 1 -> (r + c) * size.toLong()
            rowMajor -> r * matrixStride.toLong() + c * size
            else -> c * matrixStride.toLong() + r * size
        }
        val position = offset + i * arrayStride.toLong() + delta
        if (position !in 0..65536L) return emptyList()
        result.add(position.toInt())
    }
    return result
}

internal fun bufferLayout(binding: Binding?, descriptorStride: Long, length: Long): BufferLayout? {
    if (binding == null || binding.fields.isEmpty() || binding.fields.size > 128) return null
    val stride = binding.stride.takeIf { it > 0 } ?: descriptorStride
    if (stride !in 1..65536L || descriptorStride > 0 && descriptorStride != stride ||
        length <= 0 || length % stride != 0L
    ) return null
    val used = BooleanArray(stride.toInt())
    for (field in binding.fields) {
        val positions = field.positions()
        if (positions.isEmpty()) return null
        val size = widths.getValue(field.scalar)
        for (offset in positions) {
            if (offset + size > stride) return null
            for (byte in offset until offset + size) {
                if (used[byte]) return null
                used[byte] = true
            }
        }
    }
    return BufferLayout(stride.toInt(), binding.fields)
}

internal class BufferLayout(val stride: Int, val fields: List<BufferField>) {
    private val positions = fields.map { it.positions() }

    fun endOf(index: Int) = positions[index].max() + widths.getValue(fields[index].scalar)

    fun preview(bytes: ByteArray, constant: Boolean): List<BindingValue> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return fields.take(3).mapIndexed { i, field ->
            val name = if (constant) field.name else "[0].${field.name}"
            val values = positions[i].indices.joinToString(", ", limit = 4) { value(buffer, 0, i, it) }
            bindingValue(name, values, field.offset, field.scalar)
        }
    }

    fun compare(before: ByteArray, after: ByteArray, first: Long): List<List<String>> {
        require(before.size == after.size)
        val prior = decode(before, first)
        return decode(after, first).mapIndexed { index, row ->
            row.mapIndexed { column, value ->
                val old = prior[index][column]
                if (old == value) value else "$old → $value"
            }
        }
    }

    fun decode(bytes: ByteArray, first: Long): List<List<String>> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return List(bytes.size / stride) { index ->
            listOf((first + index).toString()) + fields.indices.map { i ->
                positions[i].indices.joinToString(", ") { value(buffer, index, i, it) }
            }
        }
    }

    private fun value(buffer: ByteBuffer, index: Int, field: Int, component: Int): String {
        val pos = index * stride + positions[field][component]
        return when (fields[field].scalar) {
            "Float" -> buffer.getFloat(pos).toString()
            "Half" -> java.lang.Float.float16ToFloat(buffer.getShort(pos)).toString()
            "Double" -> buffer.getDouble(pos).toString()
            "SByte" -> buffer[pos].toString()
            "UByte" -> buffer[pos].toUByte().toString()
            "SShort" -> buffer.getShort(pos).toString()
            "UShort" -> buffer.getShort(pos).toUShort().toString()
            "SInt" -> buffer.getInt(pos).toString()
            "UInt" -> buffer.getInt(pos).toUInt().toString()
            "SLong" -> buffer.getLong(pos).toString()
            else -> buffer.getLong(pos).toULong().toString()
        }
    }

    fun records(bytes: ByteArray, prior: ByteArray?, first: Long, type: String, jump: (String) -> (() -> Unit)?): List<InspectorNode> {
        require(bytes.size % stride == 0 && (prior == null || prior.size == bytes.size))
        val current = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val old = prior?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
        return List(bytes.size / stride) { record ->
            InspectorNode("[${first + record}] $type") {
                variableNodes(fields.map { it.name }) { i, name ->
                    val f = fields[i]
                    val navigate = jump(f.name)
                    fun row(start: Int, count: Int) = (start until start + count).joinToString(", ") {
                        val v = value(current, record, i, it)
                        val before = old?.let { buffer -> value(buffer, record, i, it) }
                        if (before == null || before == v) v else "$before → $v"
                    }
                    fun element(index: Int, label: String): InspectorNode {
                        val size = f.rows * f.columns
                        val base = index * size
                        if (f.rows == 1 || f.columns == 1) return InspectorNode("$label = ${row(base, size)}", navigate)
                        return InspectorNode("$label · ${f.rows}×${f.columns}") {
                            List(f.rows) { r ->
                                InspectorNode("[$r]  ${row(base + r * f.columns, f.columns)}", navigate)
                            }
                        }
                    }
                    val label = "$name · ${f.scalar} +${f.offset}"
                    if (f.elements == 1) element(0, label) else InspectorNode("$label [${f.elements}]") {
                        List(f.elements) { element(it, "[$it]") }
                    }
                }
            }
        }
    }
}

internal class BufferPanel(
    session: InspectionSession,
    fragment: RuntimeFragment,
    view: BufferPreview,
    private val code: GraphCode,
    private val open: (SourceJump) -> Unit,
    private val preview: (FrameEdge, ByteArray) -> Unit,
) : ReportPanel(session) {
    private val link = view.link
    private val access = link.access
    private val start = view.start
    private val length = view.length
    private val binding = view.binding
    private val layout = view.layout
    private val source = fragment.bufferSources[access]
    private val record = source?.type?.substringAfter('<')?.removeSuffix(">") ?: binding?.record.orEmpty()
    private val raw = JBCheckBox(message("graph.hex"), layout == null)
    private val compare = JBCheckBox(message("graph.compare", link.operation.event.toString()))
    private var page = 0L
    private val previous = ActionLink(message("graph.previous")) { page--; load() }
    private val next = ActionLink(message("graph.next")) { page++; load() }
    private val range = JBLabel()
    private val variables = InspectorTree(message("graph.buffer"))
    private val records = JBCheckBox(message("graph.records"))

    init {
        raw.isEnabled = layout != null
        raw.isVisible = layout != null
        raw.addActionListener {
            page = 0L
            compare.isEnabled = !raw.isSelected
            records.isEnabled = !raw.isSelected
            load()
        }
        actions.add(previous)
        actions.add(range)
        actions.add(next)
        actions.add(raw)
        if (layout != null && binding?.kind != "constant" && length > layout.stride &&
            layout.fields.all { it.elements == 1 && it.rows * it.columns <= 4 }
        ) {
            actions.add(records)
            records.addActionListener { load() }
        }
        if (layout != null && link.from is NodeId.Operation) {
            actions.add(compare)
            compare.addActionListener { load() }
        }
        onShow = ::load
    }

    private fun load() {
        val structure = layout?.takeUnless { raw.isSelected }
        val stride = structure?.stride ?: 16
        val length = if (structure != null && binding?.kind == "constant") stride.toLong() else this.length
        val size = stride * minOf(64, 65536 / stride)
        val offset = page * size
        val count = minOf(length - offset, size.toLong()).toInt()
        previous.isEnabled = page > 0
        next.isEnabled = offset + count < length
        previous.isVisible = previous.isEnabled || next.isEnabled
        next.isVisible = previous.isVisible
        if (start < 0 || count <= 0) {
            status.text = message("graph.unsupported")
            return
        }
        val event = link.operation.event
        val before = link.from is NodeId.Version
        val comparing = structure != null && compare.isSelected
        val position = when {
            comparing -> message("graph.replayBytes")
            before -> message("graph.before", "$event")
            else -> message("graph.after", "$event")
        }
        range.text = "$position · ${start + offset}–${start + offset + count - 1} B"
        range.font = graphCodeFont(JBFont.medium().size2D)
        val headers = listOf(message("graph.offset"), message("graph.hex"))
        if (structure == null) {
            table.showRows(headers, emptyList())
            showContent(table)
        } else {
            variables.replace(emptyList())
            showContent(variables)
        }
        runTask {
            val result = query(ReplayQuery(QueryKind.BUFFER, event = event, before = before, resource = access.resource,
                offset = start + offset, count = count, compare = comparing))
            val pageData = checkNotNull(result.page)
            val bytes = pageData.bytes
            if (offset == 0L) preview(link, bytes)
            val prior = pageData.priorBytes
            if (structure != null) {
                if (!records.isSelected && structure.fields.all { it.elements == 1 && it.rows * it.columns <= 4 }) {
                    val first = offset / stride
                    val current = bytes.copyOf(stride)
                    val values = if (prior == null) structure.decode(current, first)
                    else structure.compare(prior.copyOf(stride), current, first)
                    showContent(inspectorProperties {
                        border = JBUI.Borders.empty(12)
                        if (binding?.kind != "constant") {
                            val jump = source?.let { SourceJump(it.path, it.offset, it.type) }
                            add(declarationLabel(CodeLine("[$first] $record", jump), open))
                        }
                        binding?.record?.takeIf { it.isNotBlank() && it != record }?.let {
                            add(explanation(message("graph.layoutName", it)))
                        }
                        val gaps = mutableListOf<String>()
                        var end = 0
                        for (i in structure.fields.indices.sortedBy { structure.fields[it].offset }) {
                            val field = structure.fields[i]
                            if (field.offset > end) gaps.add("+$end · ${message("graph.padding", field.offset - end)}")
                            val line = source?.fields?.get(field.name)?.let { code.declaration(source.path, it) }
                            add(fieldValue(line, field.name, field.scalar, values.single()[i + 1], field.offset, open))
                            end = maxOf(end, structure.endOf(i))
                        }
                        if (end < stride) gaps.add("+$end · ${message("graph.padding", stride - end)}")
                        if (gaps.isNotEmpty()) add(explanation(gaps.joinToString("   ")).apply {
                            font = JBFont.medium()
                        })
                    })
                    status.text = if (binding?.kind == "constant") message("graph.blockSize", stride)
                    else message("graph.recordCount", length / stride, stride)
                    return@runTask
                }
                val nodes = structure.records(bytes, prior, offset / stride, record) { member ->
                    val position = source?.fields?.get(member.substringBefore('.').substringBefore('['))
                    if (position == null) null else ({ open(SourceJump(source.path, position, member)) })
                }
                variables.replace(nodes)
                if (nodes.isNotEmpty()) variables.expandRow(0)
                status.text = if (binding?.kind == "constant") message("graph.blockSize", stride)
                else message("graph.recordCount", length / stride, stride)
                return@runTask
            }
            val rows = withContext(Dispatchers.Default) {
                (bytes.indices step 16).map { i ->
                    listOf("0x${(start + offset + i).toString(16)}",
                        HexFormat.ofDelimiter(" ").formatHex(bytes, i, minOf(i + 16, bytes.size)))
                }
            }
            table.showRows(headers, rows)
            status.text = if (layout == null) {
                val reflected = binding?.stride ?: 0
                if (reflected > 0 && (length % reflected != 0L || access.stride > 0 && access.stride != reflected)) {
                    message("graph.layoutConflict", length, reflected, access.stride.takeIf { it > 0 } ?: "—")
                } else message("graph.rawOnly")
            } else "$length B"
        }
    }
}
