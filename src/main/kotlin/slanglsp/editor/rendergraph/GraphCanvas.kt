package slanglsp.editor.rendergraph

import com.intellij.util.ui.JBUI
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JPanel
import javax.swing.JToolTip
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.pow
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.DescriptorKey
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Dimensions
import slanglsp.renderdoc.Preview

internal class GraphCanvas(
    private var scene: GraphScene,
    private val zoomChanged: (Int) -> Unit,
    private val inspect: (NodeId?, FrameEdge?) -> Unit,
    private val navigate: (NodeId) -> Unit,
    private val selection: GraphSelection = GraphSelection(),
) : JPanel() {
    private val graph get() = scene.visual
    var toggleGroup: (DescriptorKey) -> Unit = {}
    var review: ShaderReviewModel? = null
        set(value) {
            field = value
            refreshFindings()
        }
    private val content = GraphContent()
    private val transform = GraphTransform()
    private var findings = GraphFindings(scene, null)
    private var hits = GraphHitTester(scene, findings)
    var showInspector: () -> Unit = {}
    var focusNote: (ReviewNote?) -> Unit = {}
    var openSource: (SourceJump) -> Unit = {}
    private var disclosureAnchor: DescriptorKey? = null
    var inspectGroup: (DescriptorGroup, Int?) -> Unit = { _, _ -> }
    private var drag: Point? = null
    private var initial = true
    private var keyboardFocus = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }
    var viewportChanged: () -> Unit = {}
    var thumbnails: Boolean
        get() = content.thumbnails
        set(value) {
            content.thumbnails = value
            viewportChanged()
            repaint()
        }
    val previews get() = content.previews

    fun showDispatch(id: NodeId.Operation, groups: Dimensions) {
        content.dispatches[id] = message("graph.groupCount", groups.toString())
        repaint()
    }

    var sampleChanged: (FrameEdge, List<BindingValue>) -> Unit = { _, _ -> }

    fun sampleFor(edge: FrameEdge): List<BindingValue> {
        if (scene.cards[edge.version]?.binding?.preview?.link != edge) return emptyList()
        return content.samples[edge.version].orEmpty()
    }

    private inline fun visibleCards(visit: (NodeId.Version) -> Unit) {
        val area = transform.visible(width, height)
        geometry.boxes.candidates(area) { (id, box) ->
            if (id is NodeId.Version && box.right > area.minX && box.x < area.maxX &&
                box.bottom > area.minY && box.y < area.maxY
            ) visit(id)
        }
    }

    private val visibleSamples = hashSetOf<NodeId.Version>()

    fun visibleBuffers(): List<BufferPreview> {
        visibleSamples.clear()
        if (!isShowing || !thumbnails || (transform.zoom * 100).roundToInt() < 100) {
            trimSamples()
            return emptyList()
        }
        val result = mutableListOf<BufferPreview>()
        visibleCards { id ->
            val preview = scene.cards[id]?.binding?.preview ?: return@visibleCards
            if (preview.request == null) return@visibleCards
            visibleSamples.add(id)
            if (id !in content.samples) result.add(preview)
        }
        trimSamples()
        return result
    }

    private fun trimSamples() {
        if (content.samples.size <= 64) return
        val keys = content.samples.keys.iterator()
        while (content.samples.size > 64 && keys.hasNext()) {
            if (keys.next() !in visibleSamples) keys.remove()
        }
    }

    fun showBuffer(edge: FrameEdge, bytes: ByteArray) {
        val preview = scene.cards[edge.version]?.binding?.preview ?: return
        if (preview.link != edge) return
        val values = preview.sample(bytes)
        if (values.isEmpty()) return
        content.samples[edge.version] = values
        trimSamples()
        sampleChanged(edge, values)
        if (selection.selected == edge.version && selection.currentNote == null) updateTrace()
        repaint()
    }

    fun visibleTextures(): List<NodeId.Version> {
        if (!isShowing || !thumbnails) return emptyList()
        return buildList {
            visibleCards { id -> if (id in scene.inspections.cards) add(id) }
        }
    }

    fun showPreview(id: NodeId.Version, preview: Preview) {
        previews[id] = preview
        val box = graphLayout.boxes[id] ?: return
        with(transform) {
            repaint((box.x * scale + originX).toInt() - 2, (box.y * scale + originY).toInt() - 2,
                (box.width * scale).toInt() + 5, (box.height * scale).toInt() + 5)
        }
    }

    private val geometry get() = scene.geometry(transform.detail)
    val graphLayout get() = geometry.layout

    override fun addNotify() {
        super.addNotify()
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    override fun removeNotify() {
        ToolTipManager.sharedInstance().unregisterComponent(this)
        super.removeNotify()
    }

    private var tooltipVersion: NodeId.Version? = null

    fun refreshFindings() {
        val notes = review?.notes.orEmpty()
        findings = GraphFindings(scene, review)
        hits = GraphHitTester(scene, findings)
        val note = selection.currentNote
        if (note != null && note !in notes) {
            selection.currentNote = null
            updateTrace()
        }
        focusNote(selection.currentNote)
        repaint()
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

    private fun hit(event: MouseEvent) = with(transform) {
        hits.hit(GraphPointer((event.x - originX) / scale, (event.y - originY) / scale, detail, zoom, selection.currentNote))
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val hit = hit(event)
        val card = hit.card
        tooltipVersion = card?.node?.id as? NodeId.Version
        hit.note?.let { return it.description }
        if (card == null) {
            hit.trunk?.let {
                tooltipVersion = it
                return scene.cards.getValue(it).tooltip
            }
            hit.edge?.let {
                tooltipVersion = it.version
                return scene.labels.tooltip(it)
            }
            return hit.preserved?.let {
                tooltipVersion = it.version
                message("graph.retained", it.version.event.toString())
            }
        }
        hit.history?.let {
            return message(if (it.event < (card.node.id as NodeId.Version).event) "graph.previousVersion"
                else "graph.nextVersion", it.event.toString())
        }
        hit.port?.let { port ->
            tooltipVersion = port.link.version
            val push = (graph.nodes[port.link.version] as? FrameNode.Resource)?.push
            val values = push?.fields?.take(4)?.joinToString { "${it.name} = ${it.value}" }
                ?: sampleFor(port.link).takeIf { it.isNotEmpty() }?.joinToString { it.text }
            return listOfNotNull(port.code?.text, values, scene.labels.tooltip(port.link)).joinToString(" · ")
        }
        hit.stage?.let { return it.text }
        val group = hit.group
        if (group != null) {
            val slot = hit.slot
            if (slot != null) return card.bindingTooltip(group, slot)
            val more = if (group.expanded && group.slots.size > group.inline.size) {
                " · " + message("graph.moreStages", group.slots.size - group.inline.size)
            } else ""
            return group.label() + more
        }
        return buildList {
            add(card.tooltip)
            content.samples[card.node.id]?.mapTo(this) { it.text }
            findings.annotations[card.node.id]?.firstOrNull()?.let { add(it.description) }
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
                } else viewportChanged()
            }
        })
        installMouse()
        installKeyboard()
    }

    /** Return false on empty space, where the gesture can still become a pan. */
    private fun activate(hit: GraphHit, clicks: Int): Boolean {
        val card = hit.card
        val group = hit.group
        val link = hit.port?.link ?: hit.edge
        val jump = hit.binding ?: hit.stage?.jump
        when {
            hit.note != null -> showIssue(hit.note)
            hit.history != null -> reveal(hit.history)
            link != null -> {
                select(link.version, link)
                showInspector()
                if (clicks == 1) hit.port?.code?.jump?.let(openSource)
            }
            card != null && jump != null -> {
                select(card.node.id)
                showInspector()
                if (clicks == 1) openSource(jump)
            }
            group != null && hit.slot != null -> selectGroup(group, hit.slot)
            group != null -> if (clicks == 1) {
                disclosureAnchor = group.id
                toggleGroup(group.id)
            }
            card != null -> {
                if (clicks == 1 || selection.selected != card.node.id) select(card.node.id)
                showInspector()
                if (clicks == 2) navigate(card.node.id)
            }
            hit.trunk != null || hit.preserved != null -> {
                select(hit.trunk ?: hit.preserved?.to)
                showInspector()
            }
            else -> return false
        }
        return true
    }

    private fun installMouse() {
        val mouse = object : MouseAdapter() {
            private var pendingClear = false

            override fun mouseMoved(e: MouseEvent) {
                val hit = hit(e)
                cursor = if (hit.interactive) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                if (selection.hover(scene, hit)) repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                selection.clearHover()
                if (drag == null) cursor = Cursor.getDefaultCursor()
                repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                pendingClear = false
                keyboardFocus = false
                requestFocusInWindow(FocusEvent.Cause.MOUSE_EVENT)
                if (!SwingUtilities.isLeftMouseButton(e) && !SwingUtilities.isMiddleMouseButton(e)) return
                if (SwingUtilities.isLeftMouseButton(e)) {
                    if (activate(hit(e), e.clickCount)) return
                    pendingClear = true
                }
                drag = e.point
                selection.clearHover()
                cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
            }

            override fun mouseDragged(e: MouseEvent) {
                val previous = drag ?: return
                if (previous != e.point) pendingClear = false
                transform.originX += e.x - previous.x
                transform.originY += e.y - previous.y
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
    }

    private fun installKeyboard() {
        fun bind(key: String, action: () -> Unit) {
            registerKeyboardAction({
                selection.clearHover()
                keyboardFocus = true
                action()
            }, KeyStroke.getKeyStroke(key), WHEN_FOCUSED)
        }
        bind("F") { fit() }
        bind("F2") { moveIssue(1) }
        bind("shift F2") { moveIssue(-1) }
        bind("ESCAPE") { select(null) }
        bind("ENTER") {
            val jump = selection.edge?.let { link ->
                scene.cards[link.operation]?.ports?.firstOrNull { it.link == link }?.code?.jump
            }
            if (selection.selected != null) showInspector()
            jump?.let(openSource) ?: selection.activeGroup?.let(toggleGroup) ?: selection.selected?.let(navigate)
        }
        bind("F4") {
            val line = selection.edge?.let { scene.labels.code.port(it) } ?: scene.cards[selection.selected]?.binding?.type
            line?.jump?.let(openSource)
        }
        bind("alt DOWN") { cyclePort(1) }
        bind("alt UP") { cyclePort(-1) }
        bind("alt LEFT") { (selection.selected as? NodeId.Version)?.let { graph.previous[it] }?.let(::reveal) }
        bind("alt RIGHT") { (selection.selected as? NodeId.Version)?.let { graph.next[it] }?.let(::reveal) }
        bind("SPACE") {
            val groups = (graph.nodes[selection.selected] as? FrameNode.Pass)?.groups?.values?.toList().orEmpty()
            if (groups.isNotEmpty()) {
                val next = (groups.indexOfFirst { it.id == selection.activeGroup } + 1) % groups.size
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
        val id = selection.edge?.operation ?: selection.selected ?: return
        val ports = scene.cards[id]?.ports.orEmpty()
        if (ports.isEmpty()) return
        val index = ports.indexOfFirst { it.link == selection.edge }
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
        val delta = if (wayland && continuous) rotation / 0.28 else rotation * transform.uiScale * 12 * event.scrollAmount
        when {
            event.isShiftDown -> transform.originX -= delta
            continuous && !event.isControlDown && !event.isMetaDown -> transform.originY -= delta
            else -> {
                event.consume()
                zoom(1.15.pow(-rotation), event.point)
                return
            }
        }
        selection.clearHover()
        event.consume()
        viewportChanged()
        repaint()
    }

    private fun selectGroup(group: DescriptorGroup, slot: Int?) {
        selection.select(group.pass, group = group.id, slot = slot)
        updateTrace()
        inspectGroup(group, slot)
        repaint()
    }

    fun select(id: NodeId?, link: FrameEdge? = null) {
        select(id, link, null)
    }

    private fun select(id: NodeId?, link: FrameEdge?, note: ReviewNote?) {
        selection.select(id, link, note)
        updateTrace()
        inspect(note?.target ?: id, link)
        if (note != null) focusNote(note)
        repaint()
    }

    fun moveIssue(step: Int) {
        val notes = review?.notes.orEmpty()
        if (notes.isEmpty()) return
        val index = notes.indexOf(selection.currentNote)
        val note = if (index >= 0) notes[(index + step).mod(notes.size)]
        else if (step > 0) notes.first() else notes.last()
        showIssue(note)
    }

    fun showIssue(note: ReviewNote) {
        val id = scene.anchor(note)
        if (!containsCard(id)) return
        select(id, null, note)
        val box = graphLayout.boxes.getValue(id)
        transform.center(box, width, height)
        viewportChanged()
        showInspector()
    }

    private fun updateTrace() {
        selection.updateTrace(scene)
        val note = selection.currentNote
        val id = selection.selected
        getAccessibleContext().accessibleName = if (note != null) {
            "#${note.event} · ${message(note.category.key)} · ${note.description}"
        } else {
            scene.cards[id]?.lines?.plus(
                content.samples[id].orEmpty().map { it.text } + findings.annotations[id].orEmpty().map { it.description },
            )?.joinToString() ?: message("graph.title")
        }
    }

    private fun moveSelection(dx: Int, dy: Int) {
        val boxes = graphLayout.boxes
        val current = selection.selected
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

    fun reveal(next: NodeId, link: FrameEdge? = null) {
        showInspector()
        if (next !in scene.cards) {
            inspect(next, link)
            return
        }
        select(next, link)
        center(next)
    }

    fun locateHistory(next: NodeId?) {
        selection.historyEvent = next
        if (next != null) center(next) else repaint()
    }

    private fun center(next: NodeId) {
        val target = graphLayout.boxes.getValue(next)
        val visible = transform.visible(width, height)
        if (target.x < visible.minX || target.right > visible.maxX || target.y < visible.minY || target.bottom > visible.maxY) {
            selection.clearHover()
            transform.center(target, width, height)
            viewportChanged()
        }
        repaint()
    }

    fun relayout(next: GraphScene) {
        require(next.graph === scene.graph)
        val pinned = disclosureAnchor?.pass ?: selection.selected
        val old = graphLayout.boxes[pinned]
        val previousGroup = selection.activeGroup
        val pinTop = disclosureAnchor != null || previousGroup != null
        disclosureAnchor = null
        scene = next
        refreshFindings()
        selection.currentNote?.let { selection.selected = scene.anchor(it) }
        if (selection.selected != null && selection.selected !in scene.cards) {
            select((selection.selected as? NodeId.Version)?.let { NodeId.Operation(it.event) })
        } else if (previousGroup != null &&
            (graph.nodes[selection.selected] as? FrameNode.Pass)?.groups?.get(previousGroup.space) == null
        ) {
            select(selection.selected)
        } else if (selection.selected != null) {
            val link = selection.edge
            if (link != null && link !in graph.incoming[link.to].orEmpty()) selection.edge = null
            updateTrace()
        }
        val box = graphLayout.boxes[pinned] ?: graphLayout.boxes[selection.selected]
        if (old != null && box != null) {
            transform.originX += (old.x - box.x) * transform.scale
            transform.originY += (if (pinTop) old.y - box.y else old.centerY - box.centerY) * transform.scale
        }
        changed()
    }

    fun fit() {
        if (width <= 0 || height <= 0) return
        transform.fit(scene, width, height)
        changed()
    }

    fun zoom(factor: Double, anchor: Point = Point(width / 2, height / 2)) = setScale(transform.scale * factor, anchor)

    private fun setScale(requested: Double, anchor: Point) {
        transform.setScale(scene, hits, requested, anchor, width > 0 && height > 0)
        changed()
    }

    // An absolute zoom must not round below a detail threshold after multiplying by the old scale.
    fun zoomTo(percent: Int) = setScale(transform.uiScale * percent / 100, Point(width / 2, height / 2))

    fun actualSize() = zoomTo(100)

    private fun changed() {
        selection.clearHover()
        zoomChanged((transform.scale * 100 / transform.uiScale).roundToInt())
        viewportChanged()
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val painter = GraphPainter(scene, selection, findings, content, transform, keyboardFocus)
        painter.paint(graphics, this)
    }
}
