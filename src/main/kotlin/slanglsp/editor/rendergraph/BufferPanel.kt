package slanglsp.editor.rendergraph

import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.NodeId

internal class BufferPanel(
    session: InspectionSession,
    fragment: RuntimeFragment,
    private val view: BufferPreview,
    private val code: GraphCode,
    private val open: (SourceJump) -> Unit,
    private val preview: (FrameEdge, ByteArray) -> Unit,
) : ReportPanel(session) {
    private val link = view.link
    private val access = link.access
    private val length = view.length
    private val binding = view.binding
    private val layout = view.layout
    private val source = fragment.bufferSources[access]
    private val record = source?.type?.substringAfter('<')?.removeSuffix(">") ?: binding?.record.orEmpty()
    private val raw = inspectorCheckBox(message("graph.hex"), layout == null)
    private val compare = inspectorCheckBox(message("graph.compare", link.operation.event.toString()))
    private var page = 0L
    private val previous = inspectorLink(message("graph.previous")) {
        page--
        load()
    }
    private val next = inspectorLink(message("graph.next")) {
        page++
        load()
    }
    private val range = JBLabel()
    private val variables = InspectorTree(message("graph.buffer"))
    private val records = inspectorCheckBox(message("graph.records"))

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
        if (layout != null && binding?.kind != "constant" && length > layout.stride && layout.compact) {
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
        val slice = BufferSlice(view, page, raw.isSelected, compare.isSelected)
        previous.isEnabled = slice.previous
        next.isEnabled = slice.next
        previous.isVisible = slice.previous || slice.next
        next.isVisible = previous.isVisible
        val request = slice.request
        if (request == null) {
            stop()
            status.text = message("graph.unsupported")
            return
        }
        val position = when {
            request.compare -> message("graph.replayBytes")
            request.before -> message("graph.before", request.event.toString())
            else -> message("graph.after", request.event.toString())
        }
        range.text = "$position · ${request.offset}–${request.offset + request.count - 1} B"
        val structure = slice.layout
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
            val data = checkNotNull(query(request).page)
            if (slice.first == 0L) preview(link, data.bytes)
            if (structure == null) {
                val rows = withContext(Dispatchers.Default) { hexRows(data.bytes, request.offset) }
                table.showRows(headers, rows)
                status.text = rawStatus()
                return@runTask
            }
            val values = BufferRecords(structure, data.bytes, data.priorBytes, slice.first)
            if (structure.compact && !records.isSelected) showFields(values) else showRecords(values)
            status.text = if (binding?.kind == "constant") message("graph.blockSize", structure.stride)
            else message("graph.recordCount", length / structure.stride, structure.stride)
        }
    }

    private fun rawStatus(): String {
        if (layout != null) return "$length B"
        val reflected = binding?.stride ?: 0
        return if (reflected > 0 && (length % reflected != 0L || access.stride > 0 && access.stride != reflected)) {
            message("graph.layoutConflict", length, reflected, access.stride.takeIf { it > 0 } ?: "—")
        } else message("graph.rawOnly")
    }

    private fun showFields(values: BufferRecords) {
        val structure = values.layout
        showContent(inspectorProperties {
            border = JBUI.Borders.empty(12)
            if (binding?.kind != "constant") {
                val jump = source?.let { SourceJump(it.path, it.offset, it.type) }
                add(declarationLabel(CodeLine("[${values.first}] $record", jump), open))
            }
            binding?.record?.takeIf { it.isNotBlank() && it != record }?.let {
                add(explanation(message("graph.layoutName", it)))
            }
            for (i in structure.fieldOrder) {
                val field = structure.fields[i]
                val line = source?.fields?.get(field.name)?.let { code.declaration(source.path, it) }
                add(fieldValue(line, field.name, field.scalar, values.field(0, i), field.offset, open))
            }
            if (structure.padding.isNotEmpty()) {
                val gaps = structure.padding.joinToString("   ") {
                    "+${it.first} · ${message("graph.padding", it.last - it.first + 1)}"
                }
                add(explanation(gaps).apply { font = JBFont.medium() })
            }
        })
    }

    private fun showRecords(values: BufferRecords) {
        val nodes = values.nodes(record) { member ->
            val position = source?.fields?.get(member.substringBefore('.').substringBefore('['))
            if (position == null) null else ({ open(SourceJump(source.path, position, member)) })
        }
        variables.replace(nodes)
        if (nodes.isNotEmpty()) variables.expandRow(0)
    }
}
