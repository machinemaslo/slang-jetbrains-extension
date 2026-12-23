package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Graphics
import java.awt.Point
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JPanel
import javax.swing.KeyStroke
import kotlin.math.max
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.ImageRequest

internal class TextureView(private val compact: Boolean = false) : JPanel(BorderLayout()) {
    private val viewport = TextureViewport()
    val canvas = TextureCanvas(viewport)
    private var requests: TextureRequests? = null
    var session: InspectionSession? = null
        set(value) {
            requests?.cancel()
            field = value
            requests = value?.let { TextureRequests(it.scope, it::query) }
        }
    var locate: (Long) -> Boolean = { false }
    var sourceFor: (Long) -> (() -> Unit)? = { null }
    var clearHistory: () -> Unit = {}
    var historyVisible: (Boolean) -> Unit = {}
    var preview: BufferedImage?
        get() = canvas.preview
        set(value) {
            canvas.preview = value
            updateSwatch()
            canvas.repaint()
        }
    private var item: ImageRequest? = null
    private var picked: ImageRequest? = null
    private val readout = JBTextArea().apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        font = graphCodeFont(JBFont.regular().size2D)
        accessibleContext.accessibleName = message("graph.pixelValues")
    }
    private val swatch = JPanel().apply {
        preferredSize = JBUI.size(24, 24)
        isVisible = false
        val label = message("graph.displayColor")
        setToolTipText(HtmlChunk.text(label))
        accessibleContext.accessibleName = label
    }
    private val notice = JBLabel()
    private val historyPane = EventHistory { locate(it) }
    private val surface = JPanel(CardLayout())
    private val toolbar = JPanel(BorderLayout())
    private val back = inspectorLink(message("graph.backToImage")) { showHistory() }
    private val historyButton = inspectorLink(message("graph.pixelHistory")) { showHistory() }
    private val controls = if (compact) null else TextureControls(historyButton, ::zoom, ::resetControls, ::refresh) {
        canvas.wipe = it
        updatePixel()
        canvas.repaint()
    }
    private val histogram = object : JPanel() {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val bins = canvas.frame?.rendered?.statistics?.bins ?: return
            val peak = max(1, bins.max())
            g.color = chartColor.readableOn(background, foreground, 3.0)
            bins.forEachIndexed { i, count ->
                val size = (count.toDouble() / peak * height).roundToInt()
                g.fillRect(i * width / bins.size, height - size, max(1, width / bins.size), size)
            }
        }
    }

    init {
        canvas.isFocusable = true
        canvas.accessibleContext.accessibleName = message("graph.texture")
        histogram.accessibleContext.accessibleName = message("graph.stats")
        fun move(key: Int, dx: Int, dy: Int) {
            canvas.registerKeyboardAction({
                if (item == null) return@registerKeyboardAction
                val (x, y) = canvas.pixel ?: (viewport.width / 2 to viewport.height / 2)
                canvas.pinned = true
                readPixel((x + dx).coerceIn(0, viewport.width - 1) to (y + dy).coerceIn(0, viewport.height - 1))
                canvas.repaint()
            }, KeyStroke.getKeyStroke(key, 0), WHEN_FOCUSED)
        }
        move(KeyEvent.VK_LEFT, -1, 0)
        move(KeyEvent.VK_RIGHT, 1, 0)
        move(KeyEvent.VK_UP, 0, -1)
        move(KeyEvent.VK_DOWN, 0, 1)
        canvas.registerKeyboardAction({ showHistory() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
        histogram.preferredSize = JBUI.size(140, 32)
        histogram.isVisible = false
        toolbar.add(controls ?: historyButton)
        toolbar.add(back, BorderLayout.NORTH)
        back.isVisible = false
        surface.add(canvas, "image")
        surface.add(historyPane, "history")
        add(toolbar, BorderLayout.NORTH)
        add(surface, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(histogram, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    border = JBUI.Borders.empty(4, 8)
                    add(swatch, BorderLayout.WEST)
                    add(readout)
                }, BorderLayout.NORTH)
                add(notice, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
        installMouse()
        canvas.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                if (requests?.started == true || !viewport.fitted) refresh()
            }
        })
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (!isShowing) cancel()
                else if (item != null) {
                    if (requests?.started == true || controls?.comparing == true) refresh()
                    updatePixel()
                }
            }
        }
    }

    private fun installMouse() {
        val mouse = object : MouseAdapter() {
            var drag: Point? = null
            var moved = false

            override fun mousePressed(e: MouseEvent) {
                canvas.requestFocusInWindow()
                drag = e.point
                moved = false
            }

            override fun mouseDragged(e: MouseEvent) {
                val from = drag ?: return
                moved = true
                viewport.pan(e.x - from.x, e.y - from.y)
                drag = e.point
                if (canvas.pinned) updatePixel() else clearPixel()
                canvas.repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (!moved) {
                    val target = canvas.transform().texel(e.x, e.y)
                    canvas.pinned = target != null && (!canvas.pinned || canvas.pixel != target)
                    if (target == null) {
                        clearPixel()
                    } else {
                        sample(e.point)
                        if (compact) historyButton.isVisible = canvas.pinned
                    }
                    canvas.repaint()
                } else refresh()
                drag = null
            }

            override fun mouseMoved(e: MouseEvent) {
                if (!canvas.pinned && !historyPane.isVisible) sample(e.point)
            }

            override fun mouseExited(e: MouseEvent) {
                if (!canvas.pinned) clearPixel()
            }
        }
        canvas.addMouseListener(mouse)
        canvas.addMouseMotionListener(mouse)
        canvas.addMouseWheelListener { e ->
            viewport.zoomAt(canvas.width, canvas.height, e.x, e.y, e.preciseWheelRotation)
            refresh()
            e.consume()
        }
    }

    private fun zoom(value: Double) {
        viewport.zoom(value)
        refresh()
    }

    private fun cancel() {
        if (requests?.loadingHistory == true) {
            displayHistory(false)
            readout.text = ""
        }
        requests?.cancel()
        picked = null
        if (!canvas.pinned) clearPixel()
    }

    fun reset(selection: Inspection?, request: ImageRequest?) {
        preview = null
        item = request
        viewport.reset(selection, request)
        controls?.reset(selection?.comparable == true && request != null && !request.stencil)
        clearDisplay()
    }

    fun compare() {
        controls?.compare()
    }

    fun pinPixel(target: Pair<Int, Int>) {
        if (item == null || target.first !in 0 until viewport.width || target.second !in 0 until viewport.height) return
        canvas.pinned = true
        readPixel(target)
        canvas.repaint()
    }

    private fun resetControls() {
        controls?.reset()
        viewport.zoom(0.0)
        clearDisplay()
    }

    private fun clearDisplay() {
        if (historyPane.isVisible) clearHistory()
        requests?.reset()
        canvas.frame = null
        displayHistory(false)
        canvas.pinned = false
        clearPixel()
        notice.text = ""
        canvas.repaint()
    }

    private fun clearPixel() {
        requests?.cancelPick()
        picked = null
        historyButton.isEnabled = false
        if (compact) historyButton.isVisible = false
        canvas.pixel = null
        readout.text = ""
        swatch.isVisible = false
    }

    private fun refresh() {
        if (!isShowing || historyPane.isVisible) return
        updatePixel()
        if (controls == null) {
            canvas.repaint()
            return
        }
        val controller = requests ?: return
        val request = item ?: return
        val mapping = controls.mapping
        histogram.isVisible = controls.histogram
        if (mapping.high <= mapping.low || !mapping.high.isFinite() || !mapping.low.isFinite()) {
            controller.cancelRender()
            notice.text = message("graph.badRange")
            return
        }
        val query = viewport.query(request, canvas.width, canvas.height, mapping.mode)
        canvas.repaint()
        val display = TextureDisplay(query, mapping, controls.histogram)
        controller.render(display, { notice.text = it }) { frame ->
            val undefined = query.compare && !frame.query.compare
            if (undefined) controls.disableComparison()
            if ((canvas.frame?.rendered?.prior == null) != (frame.rendered.prior == null)) picked = null
            canvas.frame = frame
            updatePixel()
            notice.text = frame.summary(viewport.width, viewport.height, undefined)
            canvas.repaint()
            histogram.repaint()
        }
    }

    private fun sample(point: Point) {
        val target = canvas.transform().texel(point.x, point.y) ?: return clearPixel()
        if (canvas.pixel == target) return
        readPixel(target)
    }

    private fun updateSwatch() {
        val rgb = canvas.displayColor()
        swatch.isVisible = rgb != null
        if (rgb != null) swatch.background = JBColor(rgb, rgb)
    }

    private fun readPixel(target: Pair<Int, Int>) {
        if (item == null || requests == null) return
        canvas.pixel = target
        picked = null
        historyButton.isEnabled = true
        if (compact) historyButton.isVisible = canvas.pinned
        updatePixel()
    }

    private fun updatePixel() {
        val controller = requests ?: return
        val image = item ?: return
        val target = canvas.pixel ?: return
        if (historyPane.isVisible) return
        updateSwatch()
        val request = if (canvas.showingPrior()) image.copy(before = true) else image
        if (picked == request) return
        picked = request
        val label = if (canvas.frame?.rendered?.prior == null) "" else {
            message(if (request.before) "graph.before" else "graph.after", request.event.toString()) + "  "
        }
        controller.pick(request, target) { readout.text = label + it }
    }

    private fun displayHistory(show: Boolean) {
        (surface.layout as CardLayout).show(surface, if (show) "history" else "image")
        historyVisible(show)
        if (compact) historyButton.isVisible = !show && canvas.pixel != null
        controls?.isVisible = !show
        back.isVisible = show
        histogram.isVisible = !show && controls?.histogram == true
        notice.isVisible = !show
    }

    private fun showHistory() {
        val controller = requests ?: return
        val request = item ?: return
        val (x, y) = canvas.pixel ?: return
        if (historyPane.isVisible) {
            controller.cancelHistory()
            displayHistory(false)
            clearHistory()
            readPixel(x to y)
            canvas.requestFocusInWindow()
            return
        }
        displayHistory(true)
        canvas.pinned = true
        canvas.repaint()
        historyPane.display(emptyList())
        readout.text = "($x, $y)  ${message("graph.working")}"
        controller.history(request, x, y, failed = {
            displayHistory(false)
            readout.text = it
        }) { rows ->
            historyPane.display(pixelEntries(rows, sourceFor))
            historyPane.events.requestFocusInWindow()
            readout.text = "($x, $y)  ${message("graph.modifications", rows.size)}"
        }
    }
}
