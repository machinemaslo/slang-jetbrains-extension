package slanglsp.editor.rendergraph

import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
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
import slanglsp.renderdoc.Dimensions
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
    private var changedStages = emptyMap<NodeId, Map<Int, String>>()
    var showInspector: () -> Unit = {}
    var focusNote: (ReviewNote?) -> Unit = {}
    var openSource: (SourceJump) -> Unit = {}
    private var activeGroup: DescriptorKey? = null
    private var activeSlot: Int? = null
    private var disclosureAnchor: DescriptorKey? = null
    var inspectGroup: (DescriptorGroup, Int?) -> Unit = { _, _ -> }
    private val uiScale: Double get() = JBUIScale.scale(1f).toDouble()
    private var scale: Double = uiScale
    private var originX = 0.0
    private var originY = 0.0
    private var drag: Point? = null
    private var initial = true
    private var selected: NodeId? = null
    private var keyboardFocus = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }
    private var edge: FrameEdge? = null
    private var highlighted = emptySet<NodeId>()
    private var historyEvent: NodeId? = null
    private var trace = emptySet<FrameEdge>()
    private var direct = emptySet<FrameEdge>()
    private var hoveredLinks = emptyList<FrameEdge>()
    private var hoveredCard: NodeId? = null
    private var hoveredResource: NodeId.Version? = null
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
    private val dispatches = mutableMapOf<NodeId.Operation, String>()

    fun showDispatch(id: NodeId.Operation, groups: Dimensions) {
        dispatches[id] = message("graph.groupCount", groups.toString())
        repaint()
    }

    var sampleChanged: (FrameEdge, List<BindingValue>) -> Unit = { _, _ -> }

    fun sampleFor(edge: FrameEdge): List<BindingValue> {
        if (scene.cards[edge.version]?.binding?.preview?.link != edge) return emptyList()
        return samples[edge.version].orEmpty()
    }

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
        sampleChanged(edge, values)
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
        val markers = paths !== scene.preserved && scale / uiScale >= 0.18
        val margin = maxOf(radius, if (paths === scene.compactPaths) 15.0 else 7.0)
        var closest: FrameEdge? = null
        var best = radius * radius
        for (connector in paths) {
            val bounds = connector.bounds
            if (x < bounds.minX - margin || x > bounds.maxX + margin ||
                y < bounds.minY - margin || y > bounds.maxY + margin
            ) continue
            if (markers && connector.chevron.bounds2D.contains(x, y)) return connector.edge
            val distance = connector.distanceSquared(x, y)
            if (distance < best) {
                closest = connector.edge
                best = distance
            }
        }
        return closest
    }

    override fun addNotify() {
        super.addNotify()
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    override fun removeNotify() {
        ToolTipManager.sharedInstance().unregisterComponent(this)
        super.removeNotify()
    }

    private val detail get() = detailAt(scale, uiScale)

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
        val sources = review?.sources.orEmpty()
        changedStages = rowNotes.mapValues { (_, rows) ->
            buildMap {
                for ((position, items) in rows) {
                    val key = items.firstNotNullOfOrNull { it.shader } ?: continue
                    val path = sources[key]?.path ?: continue
                    put(position.second, path.substringAfterLast('/').substringAfterLast('\\'))
                }
            }
        }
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
                if (kotlin.math.abs(y - position.second) > 10) continue
                if (position.second in changedStages[id].orEmpty() && x in box.x.toDouble()..box.right.toDouble()) {
                    return items.first { it.shader != null }
                }
                if (kotlin.math.abs(x - position.first) <= 10) {
                    return currentNote?.takeIf { it in items } ?: items.first()
                }
            }
            val radius = minOf(9 * uiScale / scale, box.height / 4.0, box.width / 5.0)
            val badge = x in box.right - 2 * radius..box.right.toDouble() && kotlin.math.abs(y - box.y) <= radius
            val caption = detail >= Detail.PORTS && showCaption(id, notes) && x in box.x.toDouble()..box.right.toDouble() &&
                y in box.bottom.toDouble()..box.bottom + 22.0
            if (badge || caption) return currentNote?.takeIf { anchor(it) == id } ?: notes.first()
        }
        return null
    }

    private fun showCaption(id: NodeId, notes: List<ReviewNote>) =
        notes.singleOrNull()?.shader == null || changedStages[id].isNullOrEmpty()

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

    private fun cardAt(x: Double, y: Double): Card? {
        val zoom = scale / uiScale
        return scene.cards.values.firstOrNull {
            val box = it.box
            x >= box.x && x <= box.right && y >= box.y && y <= box.bottom && it.shapeAt(zoom).contains(x, y)
        }
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val x = (event.x - originX) / scale
        val y = (event.y - originY) / scale
        val card = cardAt(x, y)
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
                    ?: sampleFor(port.link).takeIf { it.isNotEmpty() }?.joinToString { it.text }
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
        addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                keyboardFocus = e.cause != FocusEvent.Cause.MOUSE_EVENT
            }

            override fun focusLost(e: FocusEvent) {
                keyboardFocus = false
            }
        })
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
                val card = cardAt(x, y)
                val detailed = card?.takeIf { detail >= Detail.PORTS }
                val resource = card?.node?.id as? NodeId.Version ?: if (card == null) trunkAt(x, y) else null
                val group = detailed?.groupAt(y)
                val links = when {
                    resource != null -> emptyList()
                    card == null -> listOfNotNull(edgeAt(e) ?: edgeAt(e, scene.preserved))
                    group != null -> group.slotAt(y - card.box.y)?.let { group.bySlot[it].orEmpty() } ?: group.links
                    else -> listOfNotNull(detailed?.portAt(x, y)?.link)
                }
                val interactive = resource != null || links.isNotEmpty() || detailed?.stageAt(y)?.jump != null || group != null ||
                    detailed?.historyAt(x, y) != null || detailed?.bindingAt(y)?.jump != null || noteAt(x, y) != null
                cursor = if (interactive) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                if (hoveredLinks == links && hoveredCard == card?.node?.id && hoveredResource == resource) return
                hoveredCard = card?.node?.id
                hoveredLinks = links
                hoveredResource = resource
                hoverTrace = when {
                    resource != null -> adjacent(resource) + preservedAt(resource)
                    links.size == 1 -> through(links.single())
                    else -> links.toSet()
                }
                hoverNodes = hoverTrace.flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                clearHover()
                if (drag == null) cursor = Cursor.getDefaultCursor()
                repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                pendingClear = false
                keyboardFocus = false
                requestFocusInWindow(FocusEvent.Cause.MOUSE_EVENT)
                if (!SwingUtilities.isLeftMouseButton(e) && !SwingUtilities.isMiddleMouseButton(e)) return
                val x = (e.x - originX) / scale
                val y = (e.y - originY) / scale
                if (SwingUtilities.isLeftMouseButton(e)) {
                    noteAt(x, y)?.let {
                        showIssue(it)
                        return
                    }
                    val card = cardAt(x, y)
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
                clearHover()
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
            registerKeyboardAction({
                clearHover()
                keyboardFocus = true
                action()
            }, KeyStroke.getKeyStroke(key), WHEN_FOCUSED)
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
        clearHover()
        event.consume()
        viewportChanged()
        repaint()
    }

    private fun selectGroup(group: DescriptorGroup, slot: Int?) {
        clearHover()
        currentNote = null
        activeGroup = group.id
        activeSlot = slot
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
        clearHover()
        currentNote = note
        activeGroup = null
        activeSlot = null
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
        clearHover()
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
            direct = trace
            highlighted = trace.flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
        }
        val related = note.related
        if (related != null) {
            val other = if (related is NodeId.Version) graph.incoming[related].orEmpty() else emptyList()
            trace = trace + other
            direct = direct + other
            highlighted = highlighted + related + other.map { it.from }
        }
        getAccessibleContext().accessibleName = "#${note.event} · ${message(note.category.key)} · ${note.description}"
    }

    private fun adjacent(id: NodeId) = buildSet {
        addAll(graph.incoming[id].orEmpty())
        addAll(graph.outgoing[id].orEmpty())
    }

    // For a read, follow the writer and that reader only. A write feeds every reader of its version.
    private fun through(link: FrameEdge) = buildSet {
        add(link)
        if (link.from is NodeId.Version) addAll(graph.incoming[link.from].orEmpty())
        else addAll(graph.outgoing[link.to].orEmpty())
    }

    private fun preservedAt(id: NodeId) = graph.preserved.filter {
        it.to == id || it.from == id || id is NodeId.Version && it.access.resource == id.resource &&
            it.to == NodeId.Operation(id.event)
    }

    private fun updateTrace(id: NodeId?, link: FrameEdge?) {
        trace = if (id == null) emptySet() else graph.trace(id, link)
        val history = if (id == null) emptyList() else preservedAt(id)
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
        val group = activeGroup?.let { (graph.nodes[id] as? FrameNode.Pass)?.groups?.get(it.space) }
        direct = when {
            id == null -> emptySet()
            group != null -> (activeSlot?.let { group.bySlot[it].orEmpty() } ?: group.links).toSet()
            link != null -> through(link)
            else -> adjacent(id) + history
        }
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
            clearHover()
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

    fun zoom(factor: Double, anchor: Point = Point(width / 2, height / 2)) = setScale(scale * factor, anchor)

    private fun setScale(requested: Double, anchor: Point) {
        val next = requested.coerceIn(minOf(scale, uiScale * 0.05), uiScale * 4)
        originX = anchor.x - (anchor.x - originX) * next / scale
        originY = anchor.y - (anchor.y - originY) * next / scale
        scale = next
        changed()
    }

    // An absolute zoom must not round below a detail threshold after multiplying by the old scale.
    fun zoomTo(percent: Int) = setScale(uiScale * percent / 100, Point(width / 2, height / 2))

    fun actualSize() = zoomTo(100)

    private fun clearHover() {
        hoveredLinks = emptyList()
        hoveredResource = null
        hoveredCard = null
        hoverTrace = emptySet()
        hoverNodes = emptySet()
    }

    private fun changed() {
        clearHover()
        zoomChanged((scale * 100 / uiScale).roundToInt())
        viewportChanged()
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as Graphics2D
        try {
            val palette = GraphPalette(background, foreground)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            if (keyboardFocus && selected == null && historyEvent == null) {
                val inset = JBUI.scale(2)
                g.color = palette.focus
                g.stroke = BasicStroke(inset.toFloat())
                g.drawRect(inset, inset, width - 2 * inset, height - 2 * inset)
            }
            g.translate(originX, originY)
            g.scale(scale, scale)
            val detail = this.detail
            val zoom = scale / uiScale
            val fonts = GraphFonts(uiScale, zoom, detail)
            g.font = fonts.regular
            val strokes = GraphStrokes(zoom)
            val primary = hoverTrace.ifEmpty { direct }
            val tracing = selected != null || hoverTrace.isNotEmpty()
            val connection = if (tracing) palette.quietPath else palette.connection
            fun pathColor(active: Boolean, related: Boolean) = when {
                active -> palette.activePath
                related -> palette.dependency
                else -> connection
            }
            fun pathStroke(active: Boolean, related: Boolean) = when {
                active -> strokes.active
                related -> strokes.dependency
                else -> strokes.normal
            }
            // Prior attachment contents continue through a partial clear without a shader read.
            for (connector in scene.preserved) {
                g.color = when {
                    connector.edge in primary -> palette.activePath
                    !tracing -> palette.preserved
                    else -> palette.quietPreserved
                }
                g.stroke = strokes.preserved
                g.draw(connector.hitPath)
            }
            for (trunk in scene.trunks.values) {
                val active = trunk.links.any { it in primary }
                val related = trunk.links.any { it in trace }
                g.color = pathColor(active, related)
                g.stroke = pathStroke(active, related).forLevel(trunk.confidence)
                g.draw(trunk.path)
            }
            for (connector in paths) {
                val bounds = connector.bounds
                if (!g.hitClip(bounds.x - 8, bounds.y - 8, bounds.width + 16, bounds.height + 16)) continue
                val link = connector.edge
                val active = link in primary
                val related = link in trace
                g.color = pathColor(active, related)
                val style = pathStroke(active, related)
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
                val active = (historyEvent ?: selected) == id
                val colors = when {
                    active -> palette.selected
                    id == hoveredCard || id == hoveredLinks.singleOrNull()?.version || id == hoveredResource -> palette.hovered
                    !tracing || id in highlighted || relatedVersion || id in hoverNodes -> palette.normal
                    else -> palette.unrelated
                }
                val preview = if (thumbnails && id is NodeId.Version) previews[id] else null
                val notes = annotations[id].orEmpty()
                val note = currentNote?.takeIf { anchor(it) == id } ?: notes.firstOrNull()
                val rows = if (detail < Detail.PORTS || !tracing) {
                    emptySet()
                } else buildSet {
                    if (hoverTrace.isNotEmpty() || selected is NodeId.Version || activeGroup != null ||
                        currentNote?.accesses?.isNotEmpty() == true
                    ) {
                        for ((link, y) in card.bindingRows) {
                            if (link in primary) add(y)
                        }
                    }
                    currentNote?.let { current ->
                        for ((position, items) in rowNotes[id].orEmpty()) {
                            if (current in items) add(position.second)
                        }
                    }
                }
                card.paint(g, active, colors, detail, zoom, strokes, preview, fonts,
                    activeGroup?.takeIf { it.pass == id }?.space, selected != null && selected == card.writtenBy,
                    samples[id].orEmpty(), markedRows[id].orEmpty(), note?.pixel, rows, changedStages[id].orEmpty(),
                    if (id is NodeId.Operation) dispatches[id] else null)
                if (active && keyboardFocus) {
                    val gap = 4.0 / zoom
                    val arc = card.shapeAt(zoom).arcWidth + 2 * gap
                    g.color = palette.focus
                    g.stroke = strokes.focus
                    g.draw(RoundRectangle2D.Double(box.x - gap, box.y - gap,
                        box.width + 2 * gap, box.height + 2 * gap, arc, arc))
                } else if ((relatedVersion || id == currentNote?.related) && id != selected && !active) {
                    g.color = palette.selectedOutline
                    g.stroke = strokes.external
                    g.draw(card.shapeAt(zoom))
                }
                if (note == null) continue
                val radius = minOf(9 / zoom, box.height / 4.0, box.width / 5.0).roundToInt()
                val left = box.right - radius * 2
                val top = box.y - radius
                g.color = colors.surface
                g.fillOval(left, top, radius * 2, radius * 2)
                note.category.paint(g, left, top, radius * 2, colors.surface)
                if (detail >= Detail.PORTS) {
                    for ((position, items) in rowNotes[id].orEmpty()) {
                        val item = currentNote?.takeIf { it in items } ?: items.first()
                        val (x, y) = position
                        val rowColor = if (y in rows) colors.highlight else colors.surface
                        item.category.paint(g, x - 8, y - 8, 16, rowColor)
                    }
                    if (showCaption(id, notes)) {
                        g.color = palette.foreground
                        val more = if (notes.size > 1) " (+${notes.size - 1})" else ""
                        g.drawString(g.clipText(note.caption, box.width - g.fontMetrics.stringWidth(more)) + more,
                            box.x, box.bottom + 18)
                    }
                }
            }
            if (detail >= Detail.PORTS) {
                g.stroke = strokes.port
                val circle = Ellipse2D.Double()
                fun socket(point: slanglsp.gpu.graph.Point, output: Boolean, active: Boolean, related: Boolean) {
                    if (!g.hitClip(point.x - 7, point.y - 7, 14, 14)) return
                    val r = (if (active) 4.0 else 3.0) / zoom
                    circle.setFrameFromCenter(point.x.toDouble(), point.y.toDouble(), point.x + r, point.y + r)
                    val color = pathColor(active, related)
                    g.color = if (output) color else palette.normal.surface
                    g.fill(circle)
                    g.color = color
                    g.draw(circle)
                }
                for (trunk in scene.trunks.values) {
                    socket(trunk.socket, true, trunk.links.any { it in primary }, trunk.links.any { it in trace })
                }
                for (connector in scene.paths) {
                    val active = connector.edge in primary
                    val related = connector.edge in trace
                    if (connector.trunk == null) socket(connector.output, true, active, related)
                    socket(connector.input, false, active, related)
                }
            }
        } finally {
            g.dispose()
        }
    }
}
