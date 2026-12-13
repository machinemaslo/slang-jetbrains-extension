package slanglsp.editor.rendergraph

import com.intellij.ui.scale.JBUIScale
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
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.pow
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.GraphLayout
import slanglsp.gpu.graph.NodeId

private val normalChevron = BasicStroke(1.9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
private val activeChevron = BasicStroke(2.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
private val focusStroke = BasicStroke(5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND)

internal class GraphScene(val graph: FrameGraph, val layout: GraphLayout, fragment: RuntimeFragment) {
    val labels = GraphLabels(graph, fragment)
    val cards: Map<NodeId, Card>
    val paths = layout.routes.map(::Connector)

    init {
        val ports = layout.routes.groupBy { it.edge.operation }
        cards = layout.boxes.mapValues { (id, box) ->
            val inputs = mutableListOf<Port>()
            val outputs = mutableListOf<Port>()
            if (id is NodeId.Operation) {
                for ((edge, points) in ports[id].orEmpty()) {
                    val output = edge.from == id
                    val y = if (output) points.first().y else points.last().y
                    val port = Port(edge, y, labels.port(edge), edge.access.bindingLabel())
                    if (output) outputs.add(port) else inputs.add(port)
                }
            }
            Card(graph.nodes.getValue(id), box, graph, labels, inputs, outputs)
        }
    }
}

internal class GraphCanvas(
    private val scene: GraphScene,
    private val zoomChanged: (Int) -> Unit,
    private val inspect: (NodeId?, FrameEdge?) -> Unit,
    private val navigate: (NodeId) -> Unit,
) : JPanel() {
    private val graph = scene.graph
    private val uiScale: Double get() = JBUIScale.scale(1f).toDouble()
    private var scale: Double = uiScale
    private var originX = 0.0
    private var originY = 0.0
    private var drag: Point? = null
    private var initial = true
    private var selected: NodeId? = null
    private var edge: FrameEdge? = null
    private var highlighted = emptySet<NodeId>()
    private var trace = emptySet<FrameEdge>()
    private var hovered: FrameEdge? = null

    private fun edgeAt(e: MouseEvent): FrameEdge? {
        val x = (e.x - originX) / scale
        val y = (e.y - originY) / scale
        val radius = 6 * uiScale / scale
        return scene.paths.firstOrNull { connector ->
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

    override fun getToolTipText(event: MouseEvent): String? = edgeAt(event)?.let(scene.labels::tooltip)

    init {
        isFocusable = true
        getAccessibleContext().accessibleName = message("graph.title")
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                if (initial && width > 0 && height > 0) {
                    initial = false
                    fit()
                }
            }
        })
        val mouse = object : MouseAdapter() {
            private var pendingClear = false

            override fun mouseMoved(e: MouseEvent) {
                val next = edgeAt(e)
                if (hovered == next) return
                hovered = next
                cursor = if (next != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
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
                    val card = scene.cards.values.firstOrNull { it.shape.contains(x, y) }
                    if (card != null) {
                        select(card.node.id)
                        if (e.clickCount == 2) navigate(card.node.id)
                        return
                    }
                    val link = edgeAt(e)
                    if (link != null) {
                        select(if (link.from is NodeId.Version) link.from else link.to, link)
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
        bind("ESCAPE") { select(null) }
        bind("ENTER") { selected?.let(navigate) }
        for (key in listOf("EQUALS", "shift EQUALS", "ADD")) bind(key) { zoom(1.2) }
        for (key in listOf("MINUS", "SUBTRACT")) bind(key) { zoom(1 / 1.2) }
        bind("LEFT") { moveSelection(-1, 0) }
        bind("RIGHT") { moveSelection(1, 0) }
        bind("UP") { moveSelection(0, -1) }
        bind("DOWN") { moveSelection(0, 1) }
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
        repaint()
    }

    private fun select(id: NodeId?, link: FrameEdge? = null) {
        selected = id
        edge = link
        trace = if (id == null) emptySet() else graph.trace(id, link)
        highlighted = buildSet {
            if (id == null) return@buildSet
            add(id)
            for (segment in trace) {
                add(segment.from)
                add(segment.to)
            }
        }
        getAccessibleContext().accessibleName = scene.cards[id]?.lines?.joinToString() ?: message("graph.title")
        inspect(id, link)
        repaint()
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
        select(next)
        val target = boxes.getValue(next)
        if (target.x * scale + originX < 0 || target.right * scale + originX > width ||
            target.y * scale + originY < 0 || target.bottom * scale + originY > height
        ) {
            originX = width / 2.0 - (target.x + target.width / 2) * scale
            originY = height / 2.0 - target.centerY * scale
        }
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

    fun actualSize() = zoom(uiScale / scale)

    private fun changed() {
        hovered = null
        zoomChanged((scale * 100 / uiScale).roundToInt())
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.translate(originX, originY)
            g.scale(scale, scale)
            g.font = font.deriveFont((font.size2D / uiScale).toFloat())
            val normal = g.composite
            val dim = AlphaComposite.SrcOver.derive(0.28f)
            val subdued = AlphaComposite.SrcOver.derive(0.68f)
            val detail = detailAt(scale / uiScale)
            if (scale >= 0.45 * uiScale) {
                val clip = g.clipBounds
                g.color = foreground
                g.composite = AlphaComposite.SrcOver.derive(0.12f)
                for (x in clip.x / 24 * 24..clip.x + clip.width step 24) {
                    for (y in clip.y / 24 * 24..clip.y + clip.height step 24) g.fillOval(x, y, 2, 2)
                }
            }
            for (connector in scene.paths) {
                val bounds = connector.bounds
                if (!g.hitClip(bounds.x - 8, bounds.y - 8, bounds.width + 16, bounds.height + 16)) continue
                val link = connector.edge
                val active = link in trace || link == hovered
                g.composite = when {
                    active -> normal
                    selected == null -> subdued
                    else -> dim
                }
                if (link == edge || link == hovered) {
                    g.color = focusColor
                    g.stroke = focusStroke
                    g.draw(connector.line)
                    g.draw(connector.chevron)
                }
                g.color = edgeColor(link.confidence)
                g.stroke = edgeStroke(active)
                g.draw(connector.line)
                g.stroke = if (active) activeChevron else normalChevron
                g.draw(connector.chevron)
            }
            for ((id, card) in scene.cards) {
                val box = card.box
                if (!g.hitClip(box.x - 6, box.y - 6, box.width + 12, box.height + 12)) continue
                g.composite = if (selected == null || id in highlighted) normal else dim
                card.paint(g, selected == id, foreground, detail)
            }
        } finally {
            g.dispose()
        }
    }
}
