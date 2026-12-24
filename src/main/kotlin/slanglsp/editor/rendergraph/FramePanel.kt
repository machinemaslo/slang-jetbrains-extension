package slanglsp.editor.rendergraph

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.Graphics
import javax.swing.table.DefaultTableCellRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ReplayRow

internal class FramePanel(
    session: InspectionSession,
    fragment: RuntimeFragment,
    private val graph: FrameGraph,
    private val inspections: Inspections,
    private val names: Map<NodeId, String>,
    private val canvas: GraphCanvas,
    private val source: (Long) -> (() -> Unit)?,
) : ReportPanel(session) {
    private val frame = fragment.frame
    val selector = ComboBox(arrayOf(message("graph.overview"), message("graph.eventTree"),
        message("graph.resources"), message("graph.interval"), message("graph.analysis")))
    private val tree by lazy { InspectorTree(message("graph.frame")) }
    private val counters = ComboBox<String>()
    private var available = emptyList<ReplayRow>()
    private val measure = inspectorLink(message("graph.measure")) { measure() }
    private val scanButton = inspectorLink(message("graph.scan")) { scan() }
    private val counterButton = inspectorLink(message("graph.counters")) { enumerate() }
    private var report: FrameReport? = null
    private var initialized = false
    var reviewMatches: (List<ReviewNote>) -> Unit = {}

    init {
        selector.accessibleContext.accessibleName = message("graph.frame")
        counters.accessibleContext.accessibleName = message("graph.counter")
        actions.add(selector, 0)
        actions.add(scanButton)
        actions.add(counterButton)
        actions.add(counters)
        actions.add(measure)
        selector.addActionListener {
            stop()
            initialized = false
            if (isShowing) display()
        }
        onShow = { if (!initialized) display() }
    }

    private fun reveal(id: NodeId, link: FrameEdge? = null) {
        if (link != null || canvas.containsCard(id)) {
            status.text = ""
            canvas.reveal(id, link)
        } else {
            val event = when (id) {
                is NodeId.Operation -> id.event
                is NodeId.Version -> id.event
            }
            status.text = message("graph.outside", event.toString())
        }
    }

    private fun display() {
        val analysis = selector.selectedIndex == 4
        scanButton.isVisible = analysis || selector.selectedIndex == 0
        counterButton.isVisible = analysis
        counters.isVisible = analysis && available.isNotEmpty()
        measure.isVisible = counters.isVisible
        status.text = ""
        showContent(JBLabel())
        if (analysis) {
            initialized = true
            showContent(inspectorProperties {
                border = JBUI.Borders.empty(12)
                add(inspectorNote(message("graph.scan"), message("graph.scanHint")))
                add(inspectorNote(message("graph.counters"), message("graph.counterHint")))
            })
            return
        }
        runTask {
            val data = report ?: withContext(Dispatchers.Default) { FrameReport(frame, graph) }
            report = data
            status.text = ""
            when (selector.selectedIndex) {
                0 -> summary(data)
                1 -> events()
                2 -> resources(data)
                3 -> timeline(data)
            }
            initialized = true
        }
    }

    private fun summary(data: FrameReport) {
        showContent(inspectorProperties {
            border = JBUI.Borders.empty(12)
            add(inspectorHeading(message("graph.frame")))
            add(inspectorMetrics(buildList {
                add(message("graph.eventTree") to frame.events.size.toString())
                add(message("graph.DRAW") to data.draws.toString())
                add(message("graph.COMPUTE") to data.dispatches.toString())
                if (data.rays > 0) add(message("graph.RAYS") to data.rays.toString())
            }))
            add(inspectorHeading(message("graph.memory")))
            add(inspectorProperty(message("graph.resources"), data.memory.intervals.size.toString()))
            add(inspectorProperty(message("graph.bytes"), message("graph.totals", data.memory.logical,
                data.memory.knownBytes.takeIf { it > 0 } ?: "—")))
        })
    }

    private fun events() {
        tree.replace(frame.events.map { event ->
            val id = NodeId.Operation(event.id)
            val label = names[id] ?: event.marker.ifBlank { event.flags.joinToString() }.ifBlank {
                event.accesses.map { it.evidence.ifBlank { it.mode.name } }.distinct().joinToString().ifBlank { "—" }
            }
            val title = listOf("#${event.id}  $label", event.command).filter(String::isNotBlank).joinToString(" · ")
            val open = source(event.id)
            val action = { reveal(id) }
            if (event.accesses.isEmpty() && open == null) InspectorNode(title, action)
            else InspectorNode(title, action) {
                buildList {
                    if (open != null) add(InspectorNode(message("graph.open"), open))
                    val edges = (graph.incoming[id].orEmpty() + graph.outgoing[id].orEmpty()).groupBy { it.access }
                    for (access in event.accesses) {
                        val targets = edges[access].orEmpty().distinctBy { it.version }
                        val text = if (access.evidence == "Clear") {
                            listOf(message("graph.CLEAR"), targets.firstOrNull()?.version?.let(names::get) ?: access.resource,
                                access.clearValue).filter(String::isNotBlank).joinToString(" · ")
                        } else "${access.mode} · ${access.evidence} · ${access.resource}"
                        if (targets.isEmpty()) add(InspectorNode(text))
                        for (link in targets) {
                            add(InspectorNode("$text · v${link.version.generation}", { reveal(link.version, link) }))
                        }
                    }
                }
            }
        })
        showContent(tree)
    }

    private fun resources(data: FrameReport) {
        tree.replace(data.memory.intervals.groupBy { it.resource.kind }.map { (kind, spans) ->
            InspectorNode("$kind (${spans.size})") {
                spans.map { span ->
                    val resource = span.resource
                    val ids = data.versions[resource.id].orEmpty()
                    val name = ids.firstOrNull()?.let(names::get) ?: resource.name.ifBlank { resource.id }
                    InspectorNode("$name · ${resource.size} B") {
                        buildList {
                            add(InspectorNode("${resource.id} · #${span.first}–#${span.last}"))
                            for (id in ids) add(InspectorNode("v${id.generation} · #${id.event}", { reveal(id) }))
                        }
                    }
                }
            }
        })
        showContent(tree)
    }

    private fun timeline(data: FrameReport) {
        val memory = data.memory
        showContent(table)
        val rows = memory.intervals.map {
            val resource = it.resource
            listOf(data.versions[resource.id]?.firstOrNull()?.let(names::get) ?: resource.name, "${it.first}", "${it.last}", "",
                "${resource.size}", resource.allocations.joinToString().ifBlank { "—" })
        }
        table.showRows(listOf(message("graph.resource"), message("graph.first"), message("graph.last"),
            message("graph.interval"), message("graph.bytes"), message("graph.allocations")), rows, setOf(1, 2, 4))
        table.columnModel.getColumn(3).apply {
            preferredWidth = JBUI.scale(155)
            cellRenderer = object : DefaultTableCellRenderer() {
                private var interval: Interval? = null
                override fun getTableCellRendererComponent(
                    table: javax.swing.JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int,
                ): java.awt.Component {
                    interval = memory.intervals[table.convertRowIndexToModel(row)]
                    return super.getTableCellRendererComponent(table, value, selected, focus, row, column)
                }

                override fun paintComponent(g: Graphics) {
                    super.paintComponent(g)
                    val span = interval ?: return
                    val x = ((width - 4) * span.first.toDouble() / memory.end).toInt()
                    val end = ((width - 4) * span.last.toDouble() / memory.end).toInt()
                    g.color = chartColor.readableOn(background, foreground, 3.0)
                    g.fillRoundRect(x, height / 4, maxOf(4, end - x), height / 2, 4, 4)
                }
            }
        }
        table.moveColumn(3, 1)
        table.activate = { i, _ -> data.versions[memory.intervals[i].resource.id]?.firstOrNull()?.let(::reveal) }
        status.text = message("graph.interval")
    }

    private fun scan() {
        if (selector.selectedIndex != 4) selector.selectedIndex = 4
        runScan()
    }

    private fun runScan() = runTask {
        showContent(inspectorNote(message("graph.scan"), message("graph.scanHint")))
        val (completed, skipped, matches) = scanTextures(inspections.cards, names, ::query) { index, total ->
            status.text = message("graph.scanning", index, total)
        }
        currentCoroutineContext().ensureActive()
        reviewMatches(matches)
        status.text = ""
        showContent(inspectorProperties {
            border = JBUI.Borders.empty(12)
            add(inspectorNote(message("graph.scan"), message("graph.scanResult", completed, skipped, matches.size)))
            if (matches.isNotEmpty()) add(inspectorLink(message("graph.nextIssue")) { canvas.showIssue(matches.first()) })
        })
    }

    private fun enumerate() = runTask {
        val response = query(ReplayQuery(QueryKind.COUNTERS))
        available = response.rows
        counters.removeAllItems()
        for (row in available) counters.addItem(row.cells.joinToString(" · "))
        counters.isVisible = available.isNotEmpty()
        measure.isVisible = counters.isVisible
        status.text = if (available.isEmpty()) message("graph.noCounters") else response.device
    }

    private fun measure() = runTask {
        val counter = available.getOrNull(counters.selectedIndex) ?: return@runTask
        val response = query(ReplayQuery(QueryKind.MEASURE, counter = counter.event))
        val headers = listOf("#", message("graph.counter"), message("graph.unit"), "N", message("graph.median"),
            message("graph.low"), message("graph.high"))
        showContent(table)
        table.showRows(headers, response.rows.map { listOf("${it.event}") + it.cells }, setOf(0, 3, 4, 5, 6))
        table.activate = { i, _ ->
            val id = NodeId.Operation(response.rows[i].event)
            reveal(id)
        }
        status.text = if (response.rows.isEmpty()) message("graph.noCounters")
        else message("graph.replay", response.device)
    }
}
