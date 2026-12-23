package slanglsp.editor.rendergraph

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.Graphics
import java.io.IOException
import javax.swing.table.DefaultTableCellRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ReplayRow

internal data class Interval(val resource: GpuResource, val first: Long, val last: Long)

/** Counts identities rather than versions. Intervals are observations, not allocator lifetimes. */
internal class FrameMemory(frame: FrameAnalysis) {
    private val bounds = buildMap<String, LongRange> {
        for ((id, _, accesses) in frame.events) {
            for ((resource, mode) in accesses) {
                if (mode == AccessMode.BARRIER) continue
                put(resource, (get(resource)?.first ?: id)..id)
            }
        }
    }
    val intervals = frame.resources.distinctBy { it.id }.mapNotNull { data ->
        if (data.kind != "Buffer" && data.width <= 0) return@mapNotNull null
        val range = bounds[data.id] ?: return@mapNotNull null
        Interval(data, range.first, range.last)
    }.sortedBy { it.first }
    val end = maxOf(1L, frame.events.lastOrNull()?.id ?: 0L)
    val logical = intervals.sumOf { it.resource.size }
    private val allocations = intervals.flatMap { it.resource.allocations }.toSet()
    val knownBytes = frame.resources.filter { it.kind == "Memory" && it.id in allocations }
        .distinctBy { it.id }.sumOf { it.size }
}

internal class FramePanel(
    session: InspectionSession,
    fragment: RuntimeFragment,
    private val graph: FrameGraph,
    private val inspections: Inspections,
    private val names: Map<NodeId, String>,
    private val canvas: GraphCanvas,
    private val source: (Long) -> (() -> Unit)?,
) : ReportPanel(session) {
    private val frame = fragment.versions.capture.analysis
    val selector = ComboBox(arrayOf(message("graph.overview"), message("graph.eventTree"),
        message("graph.resources"), message("graph.interval"), message("graph.analysis")))
    private val tree by lazy { InspectorTree(message("graph.frame")) }
    private val counters = ComboBox<String>()
    private var available = emptyList<ReplayRow>()
    private val measure = inspectorLink(message("graph.measure")) { measure() }
    private val scanButton = inspectorLink(message("graph.scan")) { scan() }
    private val counterButton = inspectorLink(message("graph.counters")) { enumerate() }
    private var memory: FrameMemory? = null
    private var versions = emptyMap<String, List<NodeId.Version>>()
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

    private fun reveal(id: NodeId) {
        if (canvas.containsCard(id)) {
            status.text = ""
            canvas.reveal(id)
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
            val data = memory ?: withContext(Dispatchers.Default) {
                FrameMemory(frame) to graph.nodes.keys.filterIsInstance<NodeId.Version>()
                    .sortedBy { it.event }.groupBy { it.resource }
            }.let { (result, nodes) ->
                versions = nodes
                memory = result
                result
            }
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

    private fun summary(data: FrameMemory) {
        showContent(inspectorProperties {
            border = JBUI.Borders.empty(12)
            add(inspectorHeading(message("graph.frame")))
            add(inspectorMetrics(listOf(
                message("graph.eventTree") to frame.events.size.toString(),
                message("graph.DRAW") to frame.events.count { "Drawcall" in it.flags }.toString(),
                message("graph.COMPUTE") to frame.events.count { "Dispatch" in it.flags }.toString(),
            )))
            add(inspectorHeading(message("graph.memory")))
            add(inspectorProperty(message("graph.resources"), data.intervals.size.toString()))
            add(inspectorProperty(message("graph.bytes"), message("graph.totals", data.logical,
                data.knownBytes.takeIf { it > 0 } ?: "—")))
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
                        val targets = edges[access].orEmpty().map { it.version }.distinct()
                        val text = if (access.evidence == "Clear") {
                            listOf(message("graph.CLEAR"), targets.firstOrNull()?.let(names::get) ?: access.resource,
                                access.clearValue).filter(String::isNotBlank).joinToString(" · ")
                        } else "${access.mode} · ${access.evidence} · ${access.resource}"
                        if (targets.isEmpty()) add(InspectorNode(text))
                        for (target in targets) add(InspectorNode("$text · v${target.generation}", { reveal(target) }))
                    }
                }
            }
        })
        showContent(tree)
    }

    private fun resources(data: FrameMemory) {
        tree.replace(data.intervals.groupBy { it.resource.kind }.map { (kind, spans) ->
            InspectorNode("$kind (${spans.size})") {
                spans.map { span ->
                    val resource = span.resource
                    val ids = versions[resource.id].orEmpty()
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

    private fun timeline(memory: FrameMemory) {
        showContent(table)
        val nodes = versions.mapValues { it.value.first() }
        val rows = memory.intervals.map {
            val resource = it.resource
            listOf(nodes[resource.id]?.let(names::get) ?: resource.name, "${it.first}", "${it.last}", "",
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
        table.activate = { i, _ -> nodes[memory.intervals[i].resource.id]?.let(::reveal) }
        status.text = message("graph.interval")
    }

    private fun scan() {
        if (selector.selectedIndex != 4) selector.selectedIndex = 4
        scanTextures()
    }

    private fun scanTextures() = runTask {
        showContent(inspectorNote(message("graph.scan"), message("graph.scanHint")))
        var skipped = 0
        var completed = 0
        val targets = inspections.cards
        val outputs = mutableMapOf<SliceKey, NodeId.Version>()
        val matches = mutableListOf<ReviewNote>()
        for ((id, selection) in targets) {
            currentCoroutineContext().ensureActive()
            status.text = message("graph.scanning", completed + skipped + 1, targets.size)
            val image = selection.request
            val width = selection.width
            val height = selection.height
            val step = maxOf(1, ((maxOf(width, height) + 511) / 512).toInt())
            val query = ReplayQuery(QueryKind.TEXELS, image, step = step, compare = selection.comparable,
                fingerprint = !image.before && selection.resource.format.isNotBlank())
            if (selection.issue != null) {
                skipped++
                continue
            }
            try {
                val data = query(query)
                val tile = checkNotNull(data.tile)
                val stats = withContext(Dispatchers.Default) { renderTile(tile, data.prior, Mapping(), false).statistics }
                val scope = if (step == 1 && tile.spec.width.toLong() == width && tile.spec.height.toLong() == height) {
                    message("graph.full")
                } else message("graph.sampled", 0, 0, step)
                fun slice(version: NodeId.Version): String {
                    val request = targets.getValue(version).request
                    return "${message("graph.slice", request.mip, request.layer)} · ${message("graph.sample")} ${request.sample}"
                }
                val match = data.sliceDigest?.let {
                    outputs.putIfAbsent(SliceKey(width, height, selection.resource.format, image.component, it), id)
                }
                if (match != null) {
                    fun record(from: NodeId.Version, to: NodeId.Version) {
                        val caption = message("graph.equalSlice", to.event.toString(), names.getValue(to))
                        val detail = "$caption · ${slice(from)}" + if (slice(from) != slice(to)) " ↔ ${slice(to)}" else ""
                        matches.add(ReviewNote(from.event, detail, version = from, related = to,
                            category = ReviewCategory.REDUNDANCY, caption = caption))
                    }
                    record(id, match)
                    record(match, id)
                }
                val observation = when {
                    stats.invalid > 0 -> stats.summary(query, tile.spec.width)
                    data.prior != null && stats.changed == 0 -> message("graph.unchanged")
                    stats.constant -> message("graph.constant")
                    else -> null
                }
                if (observation != null) {
                    val category = when {
                        stats.invalid > 0 -> ReviewCategory.CORRECTNESS
                        data.prior != null && stats.changed == 0 -> ReviewCategory.REDUNDANCY
                        else -> ReviewCategory.STRUCTURE
                    }
                    matches.add(ReviewNote(image.event, "$observation · $scope · ${slice(id)}",
                        version = id, category = category, caption = "$observation · $scope",
                        pixel = stats.invalidPixel(query, tile.spec.width)))
                }
                completed++
            } catch (error: IOException) {
                skipped++
                if (error !is RenderDocException || error.reason != Failure.UNSUPPORTED) throw error
            }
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

    private data class SliceKey(
        val width: Long,
        val height: Long,
        val format: String,
        val component: String,
        val digest: String,
    )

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
