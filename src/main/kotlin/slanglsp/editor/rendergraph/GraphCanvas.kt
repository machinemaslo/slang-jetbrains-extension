package slanglsp.editor.rendergraph

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Ellipse2D
import javax.swing.JPanel
import javax.swing.JToolTip
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.pow
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.DescriptorKey
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.GraphLayout
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Preview

internal class GraphScene(
    val graph: FrameGraph,
    val layout: GraphLayout,
    fragment: RuntimeFragment,
    val visual: FrameGraph = graph,
) {
    val labels = GraphLabels(graph, fragment)
    val inspections = Inspections(graph, fragment.versions)
    val cards: Map<NodeId, Card>
    val trunks = trunks(layout.routes)
    val paths = layout.routes.map { Connector(it, trunks[it.edge.from]) }
    val compactPaths = layout.routes.map { Connector(it, trunks[it.edge.from], 2.2) }
    val preserved = layout.preserved.map(::Connector)

    init {
        val ports = layout.routes.groupBy { it.edge.operation }
        cards = layout.boxes.mapValues { (id, box) ->
            val inputs = mutableListOf<Port>()
            val outputs = mutableListOf<Port>()
            if (id is NodeId.Operation) {
                for ((edge, points) in ports[id].orEmpty()) {
                    if ((visual.nodes[id] as FrameNode.Pass).group(edge) != null) continue
                    val output = edge.from == id
                    val y = if (output) points.first().y else points.last().y
                    val port = Port(edge, y, labels.port(edge), labels.code.port(edge))
                    if (output) outputs.add(port) else inputs.add(port)
                }
            }
            Card(visual.nodes.getValue(id), box, visual, labels, inputs, outputs)
        }
    }
}

internal class GraphCanvas(
    private var scene: GraphScene,
    private val zoomChanged: (Int) -> Unit,
    private val inspect: (NodeId?, FrameEdge?) -> Unit,
    private val navigate: (NodeId) -> Unit,
) : JPanel() {
    private val graph get() = scene.visual
    var toggleGroup: (DescriptorKey) -> Unit = {}
    var review: ShaderReviewModel? = null
        set(value) {
            field = value
            refreshFindings()
        }
    private var annotations = emptyMap<NodeId, List<ReviewNote>>()
    private var rowNotes = emptyMap<NodeId, Map<Pair<Int, Int>, List<ReviewNote>>>()
    private var markedRows = emptyMap<NodeId, Set<Int>>()
    var showInspector: () -> Unit = {}
    var focusNote: (ReviewNote?) -> Unit = {}
    var openSource: (SourceJump) -> Unit = {}
    private var activeGroup: DescriptorKey? = null
    private var disclosureAnchor: DescriptorKey? = null
    var inspectGroup: (DescriptorGroup, Int?) -> Unit = { _, _ -> }
    private val uiScale: Double get() = JBUIScale.scale(1f).toDouble()
    private var scale: Double = uiScale
    private var originX = 0.0
    private var originY = 0.0
    private var drag: Point? = null
    private var initial = true
    private var selected: NodeId? = null
    private var edge: FrameEdge? = null
    private var highlighted = emptySet<NodeId>()
    private var historyEvent: NodeId? = null
    private var trace = emptySet<FrameEdge>()
    private var hovered: FrameEdge? = null
    private var currentNote: ReviewNote? = null
    private var hoverTrace = emptySet<FrameEdge>()
    private var hoverNodes = emptySet<NodeId>()
    var viewportChanged: () -> Unit = {}
    var thumbnails = true
        set(value) {
            field = value
            viewportChanged()
            repaint()
        }
    val previews = mutableMapOf<NodeId.Version, Preview>()
    private val samples = linkedMapOf<NodeId.Version, List<BindingValue>>()

    fun visibleBuffers(): List<BufferPreview> {
        if (!isShowing || !thumbnails || (scale * 100 / uiScale).roundToInt() < 100) return emptyList()
        return scene.cards.values.asSequence().filter { card ->
            val box = card.box
            card.node.id !in samples && box.right * scale + originX > 0 && box.x * scale + originX < width &&
                box.bottom * scale + originY > 0 && box.y * scale + originY < height
        }.mapNotNull { it.binding?.preview }.filter { it.request != null }.take(8).toList()
    }

    fun showBuffer(edge: FrameEdge, bytes: ByteArray) {
        val preview = scene.cards[edge.version]?.binding?.preview ?: return
        if (preview.link != edge) return
        val values = preview.sample(bytes)
        if (values.isEmpty()) return
        samples[edge.version] = values
        if (samples.size > 64) samples.remove(samples.keys.first())
        if (selected == edge.version && currentNote == null) updateTrace(selected, this.edge)
        repaint()
    }

    fun visibleTextures(): List<NodeId.Version> {
        if (!isShowing || !thumbnails) return emptyList()
        return scene.inspections.cards.keys.filter { id ->
            val box = scene.layout.boxes[id] ?: return@filter false
            box.right * scale + originX > 0 && box.x * scale + originX < width &&
                box.bottom * scale + originY > 0 && box.y * scale + originY < height
        }
    }

    fun showPreview(id: NodeId.Version, preview: Preview) {
        previews[id] = preview
        val box = scene.layout.boxes[id] ?: return
        repaint((box.x * scale + originX).toInt() - 2, (box.y * scale + originY).toInt() - 2,
            (box.width * scale).toInt() + 5, (box.height * scale).toInt() + 5)
    }

    private val paths get() = if (scale / uiScale < 0.55) scene.compactPaths else scene.paths

    private fun trunkAt(x: Double, y: Double): NodeId.Version? {
        val radius = minOf(5 * uiScale / scale, 7.0)
        return scene.trunks.values.firstOrNull {
            x in it.socket.x.toDouble()..it.x + radius && (kotlin.math.abs(it.socket.y - y) <= radius ||
                x >= it.x - radius && y in it.top - radius..it.bottom + radius)
        }?.source
    }

    private fun edgeAt(e: MouseEvent, paths: List<Connector> = this.paths): FrameEdge? {
        val x = (e.x - originX) / scale
        val y = (e.y - originY) / scale
        val radius = 6 * uiScale / scale
        return paths.firstOrNull { connector ->
            val bounds = connector.bounds
            val margin = maxOf(radius, 7.0)
            if (x < bounds.minX - margin || x > bounds.maxX + margin ||
                y < bounds.minY - margin || y > bounds.maxY + margin
            ) return@firstOrNull false
            connector.chevron.bounds2D.contains(x, y) ||
                BasicStroke((2 * radius).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    .createStrokedShape(connector.hitPath).contains(x, y)
        }?.edge
    }

    override fun addNotify() {
        super.addNotify()
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    override fun removeNotify() {
        ToolTipManager.sharedInstance().unregisterComponent(this)
        super.removeNotify()
    }

    private val detail get() = detailAt(scale / uiScale)

    private var tooltipVersion: NodeId.Version? = null

    /** In a collapsed descriptor set, the owning pass is the visible target for an external input. */
    private fun anchor(note: ReviewNote) = note.target.takeIf(::containsCard) ?: NodeId.Operation(note.event)

    fun refreshFindings() {
        val notes = review?.notes.orEmpty()
        annotations = notes.groupBy(::anchor)
        rowNotes = annotations.mapValues { (id, items) ->
            val card = scene.cards[id] ?: return@mapValues emptyMap()
            items.flatMap { note -> card.findingRows(note).map { it to note } }.groupBy({ it.first }, { it.second })
        }
        markedRows = rowNotes.mapValues { (_, rows) -> rows.keys.mapTo(hashSetOf()) { it.second } }
        val note = currentNote
        if (note != null && note !in notes) {
            currentNote = null
            updateTrace(selected, edge)
        }
        focusNote(currentNote)
        repaint()
    }

    private fun noteAt(x: Double, y: Double): ReviewNote? {
        for ((id, notes) in annotations) {
            val box = scene.layout.boxes[id] ?: continue
            if (detail >= Detail.PORTS) for ((position, items) in rowNotes[id].orEmpty()) {
                if (kotlin.math.abs(x - position.first) <= 10 && kotlin.math.abs(y - position.second) <= 10) {
                    return currentNote?.takeIf { it in items } ?: items.first()
                }
            }
            val radius = minOf(9 * uiScale / scale, box.height / 4.0, box.width / 5.0)
            val badge = x in box.right - 2 * radius..box.right.toDouble() && kotlin.math.abs(y - box.y) <= radius
            val caption = detail >= Detail.PORTS && x in box.x.toDouble()..box.right.toDouble() &&
                y in box.bottom.toDouble()..box.bottom + 22.0
            if (badge || caption) return currentNote?.takeIf { anchor(it) == id } ?: notes.first()
        }
        return null
    }

    override fun createToolTip(): JToolTip {
        val image = if (thumbnails) previews[tooltipVersion]?.image else null
        if (image == null) return super.createToolTip()
        return object : JToolTip() {
            init {
                component = this@GraphCanvas
            }

            override fun getPreferredSize() = super.getPreferredSize().apply {
                width = maxOf(width, JBUI.scale(312))
                height += JBUI.scale(256)
            }

            override fun paintComponent(g: Graphics) {
                val painter = g.create() as Graphics2D
                try {
                    painter.color = background
                    painter.fillRect(0, 0, width, height)
                    painter.color = foreground
                    painter.drawString(tipText.orEmpty(), JBUI.scale(4), painter.fontMetrics.ascent + JBUI.scale(3))
                    painter.fitImage(image, 0, height - JBUI.scale(252), width, JBUI.scale(244))
                } finally {
                    painter.dispose()
                }
            }
        }
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val x = (event.x - originX) / scale
        val y = (event.y - originY) / scale
        val card = scene.cards.values.firstOrNull { it.shape.contains(x, y) }
        tooltipVersion = card?.node?.id as? NodeId.Version
        noteAt(x, y)?.let { return it.description }
        if (card == null) {
            trunkAt(x, y)?.let {
                tooltipVersion = it
                return scene.cards.getValue(it).tooltip
            }
            edgeAt(event)?.let {
                tooltipVersion = it.version
                return scene.labels.tooltip(it)
            }
            return edgeAt(event, scene.preserved)?.let {
                tooltipVersion = it.version
                message("graph.retained", it.version.event.toString())
            }
        }
        if (detail >= Detail.PORTS) {
            card.historyAt(x, y)?.let {
                return message(if (it.event < (card.node.id as NodeId.Version).event) "graph.previousVersion"
                    else "graph.nextVersion", it.event.toString())
            }
            card.portAt(x, y)?.let { port ->
                tooltipVersion = port.link.version
                val push = (graph.nodes[port.link.version] as? FrameNode.Resource)?.push
                val values = push?.fields?.take(4)?.joinToString { "${it.name} = ${it.value}" }
                    ?: samples[port.link.version]?.takeIf {
                        scene.cards[port.link.version]?.binding?.preview?.link == port.link
                    }?.joinToString { it.text }
                return listOfNotNull(port.code?.text, values, scene.labels.tooltip(port.link)).joinToString(" · ")
            }
            card.stageAt(y)?.let { return it.text }
        }
        val group = if (detail >= Detail.PORTS) card.groupAt(y) else null
        if (group != null) {
            val slot = group.slotAt(y - card.box.y)
            if (slot != null) return card.bindingTooltip(group, slot)
            val more = if (group.expanded && group.slots.size > group.inline.size) {
                " · " + message("graph.moreStages", group.slots.size - group.inline.size)
            } else ""
            return group.label() + more
        }
        return buildList {
            add(card.tooltip)
            samples[card.node.id]?.mapTo(this) { it.text }
            annotations[card.node.id]?.firstOrNull()?.let { add(it.description) }
        }.joinToString(" · ")
    }

    init {
        isFocusable = true
        getAccessibleContext().accessibleName = message("graph.title")
        addHierarchyListener { viewportChanged() }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                if (initial && width > 0 && height > 0) {
                    initial = false
                    fit()
                }
                viewportChanged()
            }
        })
        val mouse = object : MouseAdapter() {
            private var pendingClear = false

            override fun mouseMoved(e: MouseEvent) {
                val x = (e.x - originX) / scale
                val y = (e.y - originY) / scale
                val card = scene.cards.values.firstOrNull { it.shape.contains(x, y) }
                val detailed = card?.takeIf { detail >= Detail.PORTS }
                val resource = card?.node?.id as? NodeId.Version ?: if (card == null) trunkAt(x, y) else null
                val next = when {
                    resource != null -> graph.incoming[resource]?.firstOrNull() ?: graph.outgoing[resource]?.firstOrNull()
                    card == null -> edgeAt(e)
                    else -> detailed?.portAt(x, y)?.link
                }
                val interactive = next != null || detailed?.stageAt(y)?.jump != null || detailed?.groupAt(y) != null ||
                    detailed?.historyAt(x, y) != null || detailed?.bindingAt(y)?.jump != null || noteAt(x, y) != null ||
                    card == null && edgeAt(e, scene.preserved) != null
                cursor = if (interactive) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                if (hovered == next) return
                hovered = next
                hoverTrace = next?.let {
                    (graph.incoming[it.version].orEmpty() + graph.outgoing[it.version].orEmpty()).toSet()
                }.orEmpty()
                hoverNodes = hoverTrace.flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = null
                if (drag == null) cursor = Cursor.getDefaultCursor()
                repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                pendingClear = false
                requestFocusInWindow()
                if (!SwingUtilities.isLeftMouseButton(e) && !SwingUtilities.isMiddleMouseButton(e)) return
                val x = (e.x - originX) / scale
                val y = (e.y - originY) / scale
                if (SwingUtilities.isLeftMouseButton(e)) {
                    noteAt(x, y)?.let {
                        showIssue(it)
                        return
                    }
                    val card = scene.cards.values.firstOrNull { it.shape.contains(x, y) }
                    if (card != null) {
                        if (detail >= Detail.PORTS) {
                            card.historyAt(x, y)?.let {
                                reveal(it)
                                return
                            }
                            card.bindingAt(y)?.jump?.let {
                                select(card.node.id)
                                showInspector()
                                if (e.clickCount == 1) openSource(it)
                                return
                            }
                            card.portAt(x, y)?.let { port ->
                                select(port.link.version, port.link)
                                showInspector()
                                if (e.clickCount == 1) port.code?.jump?.let(openSource)
                                return
                            }
                            card.stageAt(y)?.jump?.let {
                                select(card.node.id)
                                showInspector()
                                if (e.clickCount == 1) openSource(it)
                                return
                            }
                        }
                        val group = if (detail >= Detail.PORTS) card.groupAt(y) else null
                        if (group != null) {
                            val slot = group.slotAt(y - card.box.y)
                            if (slot != null) {
                                selectGroup(group, slot)
                            } else if (e.clickCount == 1) {
                                disclosureAnchor = group.id
                                toggleGroup(group.id)
                            }
                            return
                        }
                        if (e.clickCount == 1 || selected != card.node.id) select(card.node.id)
                        showInspector()
                        if (e.clickCount == 2) navigate(card.node.id)
                        return
                    }
                    trunkAt(x, y)?.let {
                        select(it)
                        showInspector()
                        return
                    }
                    val link = edgeAt(e)
                    if (link != null) {
                        select(link.version, link)
                        showInspector()
                        return
                    }
                    edgeAt(e, scene.preserved)?.let {
                        select(it.to)
                        showInspector()
                        return
                    }
                    pendingClear = true
                }
                drag = e.point
                hovered = null
                cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
            }

            override fun mouseDragged(e: MouseEvent) {
                val previous = drag ?: return
                if (previous != e.point) pendingClear = false
                originX += e.x - previous.x
                originY += e.y - previous.y
                drag = e.point
                viewportChanged()
                repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (pendingClear && SwingUtilities.isLeftMouseButton(e)) select(null)
                pendingClear = false
                drag = null
                cursor = Cursor.getDefaultCursor()
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(::scroll)
        fun bind(key: String, action: () -> Unit) {
            registerKeyboardAction({ action() }, KeyStroke.getKeyStroke(key), WHEN_FOCUSED)
        }
        bind("F") { fit() }
        bind("F2") { moveIssue(1) }
        bind("shift F2") { moveIssue(-1) }
        bind("ESCAPE") { select(null) }
        bind("ENTER") {
            val jump = edge?.let { scene.cards[it.operation]?.ports?.firstOrNull { port -> port.link == it }?.code?.jump }
            if (selected != null) showInspector()
            jump?.let(openSource) ?: activeGroup?.let(toggleGroup) ?: selected?.let(navigate)
        }
        bind("F4") {
            val line = edge?.let { scene.labels.code.port(it) } ?: scene.cards[selected]?.binding?.type
            line?.jump?.let(openSource)
        }
        bind("alt DOWN") { cyclePort(1) }
        bind("alt UP") { cyclePort(-1) }
        bind("alt LEFT") { (selected as? NodeId.Version)?.let { graph.previous[it] }?.let(::reveal) }
        bind("alt RIGHT") { (selected as? NodeId.Version)?.let { graph.next[it] }?.let(::reveal) }
        bind("SPACE") {
            val groups = (graph.nodes[selected] as? FrameNode.Pass)?.groups?.values?.toList().orEmpty()
            if (groups.isNotEmpty()) {
                val next = (groups.indexOfFirst { it.id == activeGroup } + 1) % groups.size
                selectGroup(groups[next], null)
            }
        }
        for (key in listOf("EQUALS", "shift EQUALS", "ADD")) bind(key) { zoom(1.2) }
        for (key in listOf("MINUS", "SUBTRACT")) bind(key) { zoom(1 / 1.2) }
        bind("LEFT") { moveSelection(-1, 0) }
        bind("RIGHT") { moveSelection(1, 0) }
        bind("UP") { moveSelection(0, -1) }
        bind("DOWN") { moveSelection(0, 1) }
    }

    private fun cyclePort(step: Int) {
        val id = edge?.operation ?: selected ?: return
        val ports = scene.cards[id]?.ports.orEmpty()
        if (ports.isEmpty()) return
        val index = ports.indexOfFirst { it.link == edge }
        val port = ports[when {
            index >= 0 -> (index + step).mod(ports.size)
            step < 0 -> ports.lastIndex
            else -> 0
        }]
        select(port.link.version, port.link)
        center(id)
        showInspector()
        getAccessibleContext().accessibleName = port.code?.text ?: port.name
    }

    private fun scroll(event: MouseWheelEvent) {
        val rotation = event.preciseWheelRotation
        if (event.isConsumed || rotation == 0.0) return
        // JBR represents horizontal scrolling with Shift. Wayland finger vectors use one unit,
        // whereas physical wheel steps use three. Other peers may only expose fractional deltas.
        val wayland = toolkit.javaClass.simpleName == "WLToolkit"
        val continuous = event.scrollType == MouseWheelEvent.WHEEL_UNIT_SCROLL &&
            (if (wayland) event.scrollAmount == 1 else rotation != event.wheelRotation.toDouble())
        val delta = if (wayland && continuous) rotation / 0.28 else rotation * uiScale * 12 * event.scrollAmount
        when {
            event.isShiftDown -> originX -= delta
            continuous && !event.isControlDown && !event.isMetaDown -> originY -= delta
            else -> zoom(1.15.pow(-rotation), event.point)
        }
        hovered = null
        event.consume()
        viewportChanged()
        repaint()
    }

    private fun selectGroup(group: DescriptorGroup, slot: Int?) {
        currentNote = null
        activeGroup = group.id
        historyEvent = null
        selected = group.pass
        edge = null
        updateTrace(group.pass, null)
        inspectGroup(group, slot)
        repaint()
    }

    fun select(id: NodeId?, link: FrameEdge? = null) {
        select(id, link, null)
    }

    private fun select(id: NodeId?, link: FrameEdge?, note: ReviewNote?) {
        currentNote = note
        activeGroup = null
        historyEvent = null
        selected = id
        edge = link
        updateTrace(id, link)
        inspect(note?.target ?: id, link)
        if (note != null) focusNote(note)
        repaint()
    }

    fun moveIssue(step: Int) {
        val notes = review?.notes.orEmpty()
        if (notes.isEmpty()) return
        val index = notes.indexOf(currentNote)
        val note = if (index >= 0) notes[(index + step).mod(notes.size)]
        else if (step > 0) notes.first() else notes.last()
        showIssue(note)
    }

    fun showIssue(note: ReviewNote) {
        val id = anchor(note)
        if (!containsCard(id)) return
        select(id, null, note)
        val box = scene.layout.boxes.getValue(id)
        originX = width / 2.0 - (box.x + box.width / 2) * scale
        originY = height / 2.0 - box.centerY * scale
        viewportChanged()
        showInspector()
    }

    private fun highlightIssue(id: NodeId, note: ReviewNote) {
        val matching = if (note.accesses.isEmpty()) emptySet() else {
            (graph.incoming[id].orEmpty() + graph.outgoing[id].orEmpty()).filter {
                it.access in note.accesses
            }.toSet()
        }
        if (matching.isNotEmpty()) {
            trace = matching + matching.flatMap { graph.incoming[it.version].orEmpty() }
            highlighted = trace.flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
        }
        val related = note.related
        if (related != null) {
            val other = if (related is NodeId.Version) graph.incoming[related].orEmpty() else emptyList()
            trace = trace + other
            highlighted = highlighted + related + other.map { it.from }
        }
        getAccessibleContext().accessibleName = "#${note.event} · ${message(note.category.key)} · ${note.description}"
    }

    private fun updateTrace(id: NodeId?, link: FrameEdge?) {
        trace = if (id == null) emptySet() else graph.trace(id, link)
        val history = if (id == null) emptyList() else graph.preserved.filter {
            it.to == id || it.from == id || id is NodeId.Version && it.access.resource == id.resource &&
                it.to == NodeId.Operation(id.event)
        }
        if (history.isNotEmpty()) {
            trace = trace + history.flatMap { graph.incoming[it.from].orEmpty() }
        }
        highlighted = buildSet {
            if (id == null) return@buildSet
            add(id)
            for ((from, to) in trace) {
                add(from)
                add(to)
            }
            for ((from, to) in history) {
                add(from)
                add(to)
            }
        }
        getAccessibleContext().accessibleName = scene.cards[id]?.lines?.plus(
            samples[id].orEmpty().map { it.text } + annotations[id].orEmpty().map { it.description },
        )?.joinToString() ?: message("graph.title")
        if (id != null) currentNote?.let { highlightIssue(id, it) }
    }

    private fun moveSelection(dx: Int, dy: Int) {
        val boxes = scene.layout.boxes
        val current = selected
        val box = boxes[current]
        val next = when {
            current == null || box == null -> boxes.keys.firstOrNull()
            dx < 0 -> graph.incoming[current]?.firstOrNull()?.from
            dx > 0 -> graph.outgoing[current]?.firstOrNull()?.to
            else -> boxes.entries.filter { (_, b) -> b.x == box.x && (b.y - box.y) * dy > 0 }
                .minByOrNull { (_, b) -> (b.y - box.y) * dy }?.key
        } ?: return
        reveal(next)
    }

    fun containsCard(id: NodeId) = id in scene.cards

    fun reveal(next: NodeId) {
        showInspector()
        if (next !in scene.cards) {
            inspect(next, null)
            return
        }
        select(next)
        center(next)
    }

    fun locateHistory(next: NodeId?) {
        historyEvent = next
        if (next != null) center(next) else repaint()
    }

    private fun center(next: NodeId) {
        val target = scene.layout.boxes.getValue(next)
        if (target.x * scale + originX < 0 || target.right * scale + originX > width ||
            target.y * scale + originY < 0 || target.bottom * scale + originY > height
        ) {
            originX = width / 2.0 - (target.x + target.width / 2) * scale
            originY = height / 2.0 - target.centerY * scale
            viewportChanged()
        }
        repaint()
    }

    fun relayout(next: GraphScene) {
        require(next.graph === scene.graph)
        val pinned = disclosureAnchor?.pass ?: selected
        val old = scene.layout.boxes[pinned]
        val previousGroup = activeGroup
        val pinTop = disclosureAnchor != null || previousGroup != null
        disclosureAnchor = null
        scene = next
        refreshFindings()
        currentNote?.let { selected = anchor(it) }
        if (selected != null && selected !in scene.cards) {
            select((selected as? NodeId.Version)?.let { NodeId.Operation(it.event) })
        } else if (previousGroup != null && (graph.nodes[selected] as? FrameNode.Pass)?.groups?.get(previousGroup.space) == null) {
            select(selected)
        } else if (selected != null) {
            if (edge != null && edge !in graph.edges) edge = null
            updateTrace(selected, edge)
        }
        val box = next.layout.boxes[pinned] ?: next.layout.boxes[selected]
        if (old != null && box != null) {
            originX += (old.x - box.x) * scale
            originY += (if (pinTop) old.y - box.y else old.centerY - box.centerY) * scale
        }
        changed()
    }

    fun fit() {
        if (width <= 0 || height <= 0) return
        scale = minOf(uiScale, width.toDouble() / scene.layout.width, height.toDouble() / scene.layout.height)
        originX = (width - scene.layout.width * scale) / 2
        originY = (height - scene.layout.height * scale) / 2
        changed()
    }

    fun zoom(factor: Double, anchor: Point = Point(width / 2, height / 2)) {
        val next = (scale * factor).coerceIn(minOf(scale, uiScale * 0.05), uiScale * 4)
        originX = anchor.x - (anchor.x - originX) * next / scale
        originY = anchor.y - (anchor.y - originY) * next / scale
        scale = next
        changed()
    }

    fun zoomTo(percent: Int) = zoom(uiScale * percent / (scale * 100))

    fun actualSize() = zoomTo(100)

    private fun changed() {
        hovered = null
        zoomChanged((scale * 100 / uiScale).roundToInt())
        viewportChanged()
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as Graphics2D
        try {
            val text = foreground
            val dark = ColorUtil.isDark(background)
            val surface = if (dark) ColorUtil.mix(background, text, 0.075)
            else ColorUtil.mix(background, JBColor.WHITE, 0.85)
            if (!dark) {
                g.color = ColorUtil.mix(background, text, 0.045)
                g.fillRect(0, 0, width, height)
            }
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.translate(originX, originY)
            g.scale(scale, scale)
            val regular = JBFont.regular()
            g.font = regular.deriveFont(java.awt.Font.PLAIN, (regular.size2D / uiScale).toFloat())
            val normal = g.composite
            val dim = AlphaComposite.SrcOver.derive(0.28f)
            val detail = this.detail
            val zoom = scale / uiScale
            val code = if (detail >= Detail.PORTS) graphCodeFont(maxOf(g.font.size2D, (11.5 / zoom).toFloat())) else g.font
            val strokes = GraphStrokes(zoom)
            val connection = ColorUtil.mix(background, text, if (dark) 0.50 else 0.55)
            // Prior attachment contents continue through a partial clear without a shader read.
            for (connector in scene.preserved) {
                val active = connector.edge.from in highlighted && connector.edge.to in highlighted
                g.composite = if (selected == null || active) normal else dim
                g.color = if (active) focusColor else CardSymbol.CLEAR.accent
                g.stroke = strokes.preserved
                g.draw(connector.hitPath)
            }
            for (trunk in scene.trunks.values) {
                val active = trunk.links.any { it in trace || hovered != null && it in hoverTrace }
                g.composite = if (active || selected == null) normal else dim
                g.color = if (active) focusColor else connection
                g.stroke = (if (active) strokes.active else strokes.normal).forLevel(trunk.confidence)
                g.draw(trunk.path)
            }
            for (connector in paths) {
                val bounds = connector.bounds
                if (!g.hitClip(bounds.x - 8, bounds.y - 8, bounds.width + 16, bounds.height + 16)) continue
                val link = connector.edge
                val active = link in trace || hovered != null && link in hoverTrace
                g.composite = if (active || selected == null) normal else dim
                g.color = if (active) focusColor else connection
                val style = if (active) strokes.active else strokes.normal
                g.stroke = style.forLevel(link.confidence)
                if (zoom < 0.18) {
                    g.draw(connector.hitPath)
                    continue
                }
                g.draw(connector.line)
                g.stroke = style.solid
                g.draw(connector.chevron)
            }
            for ((id, card) in scene.cards) {
                val box = card.box
                if (!g.hitClip(box.x - 6, box.y - 18, box.width + 12, box.height + 46)) continue
                val relatedVersion = id is NodeId.Version && id.generation > 0 &&
                    id.resource == (selected as? NodeId.Version)?.resource
                val previewing = hovered != null && id in hoverNodes
                g.composite = if (selected == null || id in highlighted || id == historyEvent || relatedVersion || previewing) {
                    normal
                } else dim
                val preview = if (thumbnails && id is NodeId.Version) previews[id] else null
                val notes = annotations[id].orEmpty()
                val note = currentNote?.takeIf { anchor(it) == id } ?: notes.firstOrNull()
                card.paint(g, (historyEvent ?: selected) == id, text, surface, detail, zoom, strokes, preview, code,
                    activeGroup?.takeIf { it.pass == id }?.space, selected != null && selected == card.writtenBy,
                    samples[id].orEmpty(), markedRows[id].orEmpty(), note?.pixel)
                if (id == hovered?.version && id != selected) {
                    g.color = focusColor
                    g.stroke = strokes.selected
                    g.draw(card.shape)
                } else if ((relatedVersion || id == currentNote?.related) && id != selected) {
                    g.color = focusColor
                    g.stroke = strokes.external
                    g.draw(card.shape)
                }
                if (detail >= Detail.PORTS) for ((link, y) in card.ports) {
                    if ((hovered == null || link !in hoverTrace) && link != edge &&
                        !(currentNote?.access != null && id == selected && link in trace)
                    ) continue
                    g.color = ColorUtil.toAlpha(focusColor, 42)
                    g.fillRoundRect(box.x + 5, y - 12, box.width - 10, 23, 8, 8)
                }
                if (note == null) continue
                val radius = minOf(9 / zoom, box.height / 4.0, box.width / 5.0).roundToInt()
                val left = box.right - radius * 2
                val top = box.y - radius
                g.color = surface
                g.fillOval(left, top, radius * 2, radius * 2)
                note.category.paintInGraph(g, left, top, radius * 2)
                if (detail >= Detail.PORTS) {
                    for ((position, items) in rowNotes[id].orEmpty()) {
                        val item = currentNote?.takeIf { it in items } ?: items.first()
                        val (x, y) = position
                        if (item == currentNote) {
                            g.color = ColorUtil.toAlpha(focusColor, 42)
                            g.fillRoundRect(box.x + 5, y - 10, box.width - 10, 20, 6, 6)
                        }
                        item.category.paintInGraph(g, x - 8, y - 8, 16)
                    }
                    g.color = text
                    val more = if (notes.size > 1) " (+${notes.size - 1})" else ""
                    g.drawString(g.clipText(note.caption, box.width - g.fontMetrics.stringWidth(more)) + more,
                        box.x, box.bottom + 18)
                }
            }
            if (detail >= Detail.PORTS) {
                g.stroke = strokes.port
                val circle = Ellipse2D.Double()
                val radius = minOf(3.5 / zoom, 3.0)
                fun socket(point: slanglsp.gpu.graph.Point, output: Boolean, active: Boolean) {
                    if (!g.hitClip(point.x - 7, point.y - 7, 14, 14)) return
                    circle.setFrameFromCenter(point.x.toDouble(), point.y.toDouble(), point.x + radius, point.y + radius)
                    val color = if (active) focusColor else connection
                    g.color = if (output) color else surface
                    g.fill(circle)
                    g.color = color
                    g.draw(circle)
                }
                for (trunk in scene.trunks.values) {
                    val active = trunk.links.any { it in trace || hovered != null && it in hoverTrace }
                    g.composite = if (active || selected == null) normal else dim
                    socket(trunk.socket, true, active)
                }
                for (connector in scene.paths) {
                    val active = connector.edge in trace || hovered != null && connector.edge in hoverTrace
                    g.composite = if (active || selected == null) normal else dim
                    if (connector.trunk == null) socket(connector.output, true, active)
                    socket(connector.input, false, active)
                }
            }
        } finally {
            g.dispose()
        }
    }
}
