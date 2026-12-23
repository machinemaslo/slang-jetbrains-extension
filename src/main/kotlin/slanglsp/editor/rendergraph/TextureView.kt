package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.IOException
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.KeyStroke
import javax.swing.SpinnerNumberModel
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayData
import slanglsp.renderdoc.ReplayQuery

internal class TextureView(private val compact: Boolean = false) : JPanel(BorderLayout()) {
    var session: InspectionSession? = null
    var locate: (Long) -> Boolean = { false }
    var sourceFor: (Long) -> (() -> Unit)? = { null }
    var clearHistory: () -> Unit = {}
    var historyVisible: (Boolean) -> Unit = {}
    var preview: BufferedImage? = null
        set(value) {
            field = value
            updateSwatch()
            canvas.repaint()
        }
    private var item: ImageRequest? = null
    private var w = 1
    private var h = 1
    private var scale = 0.0
    private var dx = 0.0
    private var dy = 0.0
    private var pixel: Pair<Int, Int>? = null
    private var pinned = false
    private var job: Job? = null
    private var pick: Job? = null
    private var history: Job? = null
    private var resetting = false
    private var loaded: ReplayQuery? = null
    private var data: ReplayData? = null
    private var rendered: RenderedTile? = null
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
    private val stats = JBCheckBox(message("graph.stats"))
    private val invalid = JBCheckBox("NaN/Inf")
    private val channels = "RGBA".mapIndexed { i, c -> JBCheckBox("$c", i != 3) }
    private val exposure = JSpinner(SpinnerNumberModel(0.0, -32.0, 32.0, 0.5))
    private val low = JSpinner(SpinnerNumberModel(0.0, null, null, 0.1))
    private val high = JSpinner(SpinnerNumberModel(1.0, null, null, 0.1))
    private val comparison = ComboBox(CompareMode.entries.map { message("graph.${it.name}") }.toTypedArray())
    private val wipe = JSlider(0, 100, 50)
    private val historyPane = EventHistory { locate(it) }
    private val surface = JPanel(CardLayout())
    private val toolbar = JPanel(BorderLayout())
    private val controls = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(5), JBUI.scale(2)))
    private val back = inspectorLink(message("graph.backToImage")) { showHistory() }
    private val historyButton = inspectorLink(message("graph.pixelHistory")) { showHistory() }
    private val histogram = object : JPanel() {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val bins = rendered?.statistics?.bins ?: return
            val peak = max(1, bins.max())
            g.color = chartColor.readableOn(background, foreground, 3.0)
            bins.forEachIndexed { i, count ->
                val size = (count.toDouble() / peak * height).roundToInt()
                g.fillRect(i * width / bins.size, height - size, max(1, width / bins.size), size)
            }
        }
    }

    val canvas: JPanel = object : JPanel(BorderLayout()) {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val t = transform()
            val graphics = g.create() as Graphics2D
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, if (t.scale >= 1)
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR else RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                fun draw(image: BufferedImage, x: Int = 0, y: Int = 0, width: Int = w, height: Int = h) {
                    graphics.drawImage(image, (t.left + x * t.scale).roundToInt(), (t.top + y * t.scale).roundToInt(),
                        (width * t.scale).roundToInt(), (height * t.scale).roundToInt(), null)
                }
                val tile = rendered
                val query = loaded
                if (tile == null || query == null) {
                    preview?.let { draw(it) }
                } else {
                    val width = minOf(w - query.x, tile.current.width * query.step)
                    val height = minOf(h - query.y, tile.current.height * query.step)
                    draw(tile.current, query.x, query.y, width, height)
                    if (tile.prior != null) {
                        val split = this.width * wipe.value / 100
                        graphics.color = markerColor
                        graphics.drawLine(split, 0, split, this.height)
                        graphics.clipRect(0, 0, split, this.height)
                        draw(tile.prior, query.x, query.y, width, height)
                    }
                }
            } finally {
                graphics.dispose()
            }
            val selected = pixel
            if (pinned && selected != null) {
                g.color = markerColor
                val x = (t.left + (selected.first + 0.5) * t.scale).roundToInt()
                val y = (t.top + (selected.second + 0.5) * t.scale).roundToInt()
                g.drawOval(x - 6, y - 6, 12, 12)
            }
        }
    }

    init {
        canvas.isFocusable = true
        canvas.accessibleContext.accessibleName = message("graph.texture")
        comparison.accessibleContext.accessibleName = message("graph.CURRENT")
        wipe.accessibleContext.accessibleName = message("graph.WIPE")
        histogram.accessibleContext.accessibleName = message("graph.stats")
        fun move(key: Int, dx: Int, dy: Int) {
            canvas.registerKeyboardAction({
                if (item == null) return@registerKeyboardAction
                val (x, y) = pixel ?: (w / 2 to h / 2)
                pinned = true
                readPixel((x + dx).coerceIn(0, w - 1) to (y + dy).coerceIn(0, h - 1))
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
        wipe.preferredSize = JBUI.size(90, 22)
        wipe.addChangeListener {
            updateSwatch()
            canvas.repaint()
        }
        controls.apply {
            add(ActionLink(message("graph.fitImage")) { zoom(0.0) })
            add(ActionLink("1:1") { zoom(1.0) })
            for (check in channels + listOf(invalid, stats)) {
                add(check)
                check.addActionListener { refresh() }
            }
            val ranges = listOf("EV" to exposure, message("graph.low") to low, message("graph.high") to high)
            for ((label, spinner) in ranges) {
                spinner.preferredSize = JBUI.size(72, 26)
                spinner.addChangeListener { refresh() }
                add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                    add(JBLabel(label).apply { labelFor = spinner }, BorderLayout.WEST)
                    add(spinner)
                })
            }
            add(comparison)
            comparison.addActionListener { refresh() }
            add(wipe)
            if (!compact) add(historyButton)
            add(ActionLink(message("graph.reset")) { resetControls() })
        }
        if (!compact) toolbar.add(controls) else toolbar.add(historyButton)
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
                dx += e.x - from.x
                dy += e.y - from.y
                drag = e.point
                canvas.repaint()
            }
            override fun mouseReleased(e: MouseEvent) {
                if (!moved) {
                    val target = transform().texel(e.x, e.y)
                    pinned = target != null && (!pinned || pixel != target)
                    if (target == null) {
                        pick?.cancel()
                        pixel = null
                        historyButton.isEnabled = false
                        if (compact) historyButton.isVisible = false
                        readout.text = ""
                        swatch.isVisible = false
                    } else {
                        sample(e.point)
                        if (compact) historyButton.isVisible = pinned
                    }
                    canvas.repaint()
                } else refresh()
                drag = null
            }
            override fun mouseMoved(e: MouseEvent) {
                if (!pinned && !historyPane.isVisible) sample(e.point)
            }
        }
        canvas.addMouseListener(mouse)
        canvas.addMouseMotionListener(mouse)
        canvas.addMouseWheelListener { e ->
            val t = transform()
            val next = (t.scale * 1.2.pow(-e.preciseWheelRotation)).coerceIn(0.001, 128.0)
            dx = e.x - canvas.width / 2.0 - (e.x - canvas.width / 2.0 - dx) * next / t.scale
            dy = e.y - canvas.height / 2.0 - (e.y - canvas.height / 2.0 - dy) * next / t.scale
            scale = next
            refresh()
            e.consume()
        }
        canvas.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                if (loaded != null || scale != 0.0) refresh()
            }
        })
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (!isShowing) cancel()
                else if (item != null && (data != null || job != null || comparison.selectedIndex != 0)) refresh()
            }
        }
    }

    private fun transform(): ImageTransform {
        val fit = minOf(canvas.width.toDouble() / w, canvas.height.toDouble() / h).coerceAtLeast(0.00001)
        val s = if (scale == 0.0) fit else scale
        return ImageTransform(w, h, s, (canvas.width - w * s) / 2 + dx, (canvas.height - h * s) / 2 + dy)
    }

    private fun zoom(value: Double) {
        scale = value
        dx = 0.0
        dy = 0.0
        refresh()
    }

    private fun cancel() {
        job?.cancel()
        pick?.cancel()
        if (history?.isActive == true) {
            displayHistory(false)
            readout.text = ""
        }
        history?.cancel()
    }

    fun reset(selection: Inspection?, request: ImageRequest?) {
        preview = null
        item = request
        w = maxOf(1, (selection?.resource?.width ?: 1L).toInt() shr (request?.mip?.toInt() ?: 0))
        h = maxOf(1, (selection?.resource?.height ?: 1L).toInt() shr (request?.mip?.toInt() ?: 0))
        comparison.isEnabled = selection?.comparable == true && request != null && !request.stencil
        resetControls()
    }

    fun compare() {
        if (comparison.isEnabled && !compact) comparison.selectedIndex = CompareMode.WIPE.ordinal
    }

    fun pinPixel(target: Pair<Int, Int>) {
        if (item == null || target.first !in 0 until w || target.second !in 0 until h) return
        pinned = true
        readPixel(target)
        canvas.repaint()
    }

    private fun resetControls() {
        cancel()
        if (historyPane.isVisible) clearHistory()
        job = null
        resetting = true
        channels.forEachIndexed { i, control -> control.isSelected = i != 3 }
        invalid.isSelected = false
        stats.isSelected = false
        histogram.isVisible = false
        exposure.value = 0.0
        low.value = 0.0
        high.value = 1.0
        comparison.selectedIndex = 0
        wipe.isVisible = false
        wipe.value = 50
        displayHistory(false)
        historyButton.isEnabled = false
        if (compact) historyButton.isVisible = false
        pixel = null
        pinned = false
        readout.text = ""
        swatch.isVisible = false
        notice.text = ""
        rendered = null
        loaded = null
        data = null
        scale = 0.0
        dx = 0.0
        dy = 0.0
        resetting = false
        canvas.repaint()
    }

    private fun refresh() {
        if (resetting || !isShowing || historyPane.isVisible) return
        if (compact) {
            canvas.repaint()
            return
        }
        val source = session ?: return
        val request = item ?: return
        job?.cancel()
        val mapping = Mapping(channels.indices.sumOf { if (channels[it].isSelected) 1 shl it else 0 },
            exposure.value as Double, low.value as Double, high.value as Double, invalid.isSelected,
            CompareMode.entries[comparison.selectedIndex])
        wipe.isVisible = mapping.mode == CompareMode.WIPE
        histogram.isVisible = stats.isSelected
        if (mapping.high <= mapping.low || !mapping.high.isFinite() || !mapping.low.isFinite()) {
            notice.text = message("graph.badRange")
            return
        }
        val t = transform()
        val span = max(minOf(w.toDouble(), canvas.width / t.scale), minOf(h.toDouble(), canvas.height / t.scale))
        val step = ceil(span / 1024).toInt()
            .coerceIn(1, maxOf(1, (max(w, h) + 1023) / 1024))
        val x = (-t.left / t.scale).toInt().coerceIn(0, max(0, w - 1024 * step))
        val y = (-t.top / t.scale).toInt().coerceIn(0, max(0, h - 1024 * step))
        val query = ReplayQuery(QueryKind.TEXELS, request, x = x, y = y, step = step,
            compare = mapping.mode != CompareMode.CURRENT)
        canvas.repaint()
        job = source.scope.launch {
            try {
                delay(85.milliseconds)
                notice.text = message("graph.working")
                val response = data?.takeIf { loaded == query } ?: source.query(query)
                if (query.compare && response.prior == null) {
                    resetting = true
                    comparison.selectedIndex = 0
                    comparison.isEnabled = false
                    wipe.isVisible = false
                    resetting = false
                }
                val tile = checkNotNull(response.tile)
                val active = if (response.prior == null) mapping.copy(mode = CompareMode.CURRENT) else mapping
                val bins = stats.isSelected
                val result = withContext(Dispatchers.Default) { renderTile(tile, response.prior, active, bins) }
                data = response
                loaded = query.copy(compare = response.prior != null)
                rendered = result
                updateSwatch()
                val scope = if (step == 1 && tile.spec.width == w && tile.spec.height == h) message("graph.full")
                else message("graph.sampled", x, y, step)
                val s = result.statistics
                notice.text = listOfNotNull(
                    when {
                        response.prior != null -> message("graph.compare", "${request.event}")
                        query.compare -> message("graph.undefined")
                        else -> null
                    },
                    scope, if (stats.isSelected || invalid.isSelected) s.summary(query, tile.spec.width) else null,
                    if (response.prior != null && s.changed == 0) message("graph.unchanged") else null,
                ).joinToString(" · ")
                canvas.repaint()
                histogram.repaint()
            } catch (error: IOException) {
                notice.text = inspectionError(error)
            }
        }
    }

    private fun sample(point: Point) {
        val target = transform().texel(point.x, point.y) ?: return
        if (pixel == target) return
        readPixel(target)
    }

    private fun updateSwatch() {
        swatch.isVisible = false
        val (x, y) = pixel ?: return
        val query = loaded
        val t = transform()
        val leftOfWipe = t.left + (x + 0.5) * t.scale < canvas.width * wipe.value / 100
        val image = rendered?.let { if (leftOfWipe) it.prior ?: it.current else it.current } ?: preview ?: return
        val u = if (query == null) x.toLong() * image.width / w else Math.floorDiv(x - query.x, query.step).toLong()
        val v = if (query == null) y.toLong() * image.height / h else Math.floorDiv(y - query.y, query.step).toLong()
        if (u !in 0L until image.width.toLong() || v !in 0L until image.height.toLong()) return
        val rgb = image.getRGB(u.toInt(), v.toInt())
        swatch.background = JBColor(rgb, rgb)
        swatch.isVisible = true
    }

    private fun readPixel(target: Pair<Int, Int>) {
        val source = session ?: return
        val request = item ?: return
        pixel = target
        updateSwatch()
        val (x, y) = target
        pick?.cancel()
        historyButton.isEnabled = true
        if (compact) historyButton.isVisible = pinned
        val query = loaded
        val tile = data?.tile
        val prefix = "($x, $y)  "
        if (query != null && tile != null && query.step == 1 && x - query.x in 0 until tile.spec.width &&
            y - query.y in 0 until tile.spec.height
        ) {
            val index = (y - query.y) * tile.spec.width + x - query.x
            readout.text = prefix + tile.spec.component + "  " + (0 until tile.spec.channels).joinToString {
                tile.value(index, it).toString()
            }
            return
        }
        readout.text = prefix
        pick = source.scope.launch {
            delay(220.milliseconds)
            try {
                val value = source.query(ReplayQuery(QueryKind.PICK, request, x = x, y = y))
                readout.text = prefix + value.rows.firstOrNull()?.cells.orEmpty().joinToString("  ")
            } catch (error: IOException) {
                readout.text = prefix + inspectionError(error)
            }
        }
    }

    private fun displayHistory(show: Boolean) {
        (surface.layout as CardLayout).show(surface, if (show) "history" else "image")
        historyVisible(show)
        if (compact) historyButton.isVisible = !show && pixel != null
        controls.isVisible = !show
        back.isVisible = show
        histogram.isVisible = !show && stats.isSelected
        notice.isVisible = !show
    }

    private fun showHistory() {
        val source = session ?: return
        val request = item ?: return
        val (x, y) = pixel ?: return
        history?.cancel()
        pick?.cancel()
        if (historyPane.isVisible) {
            displayHistory(false)
            clearHistory()
            readPixel(x to y)
            canvas.requestFocusInWindow()
            return
        }
        displayHistory(true)
        pinned = true
        canvas.repaint()
        historyPane.display(emptyList())
        history = source.scope.launch {
            try {
                readout.text = "($x, $y)  ${message("graph.working")}"
                val rows = source.query(ReplayQuery(QueryKind.HISTORY, request, x = x, y = y)).rows
                ensureActive()
                historyPane.display(pixelEntries(rows, sourceFor))
                historyPane.events.requestFocusInWindow()
                readout.text = "($x, $y)  ${message("graph.modifications", rows.size)}"
            } catch (error: IOException) {
                ensureActive()
                displayHistory(false)
                readout.text = inspectionError(error)
            }
        }
    }
}

internal fun Statistics.invalidPixel(query: ReplayQuery, width: Int): Pair<Int, Int>? {
    if (invalid == 0 || width <= 0) return null
    return query.x + firstInvalid % width * query.step to query.y + firstInvalid / width * query.step
}

internal fun Statistics.summary(query: ReplayQuery, width: Int): String = buildList {
    if (low.isFinite()) add("$low … $high")
    if (constant) add(message("graph.constant"))
    invalidPixel(query, width)?.let { (x, y) ->
        add("NaN/Inf: $invalid ($x, $y)")
    }
}.joinToString(" · ")
