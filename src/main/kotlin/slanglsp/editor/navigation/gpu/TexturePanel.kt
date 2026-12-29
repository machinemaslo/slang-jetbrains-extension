package slanglsp.editor.navigation.gpu

import com.intellij.openapi.Disposable
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Point
import java.io.IOException
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.TexturePreviews

private fun JPanel.control(title: String, component: JComponent) {
    add(JBLabel(title).apply { labelFor = component })
    add(component)
}

private fun spinner(value: Int = 0, maximum: Int = 0) = JSpinner(SpinnerNumberModel(value, 0, maximum, 1))

internal class TexturePanel(
    private val project: Project, private val choice: CaptureChoice, owner: Disposable,
) : JPanel(BorderLayout()) {
    private val resource = checkNotNull(choice.resource)
    private val original = choice.imageRequest(true)
    private val images = InspectionRequest(project, owner)
    private val picks = InspectionRequest(project, owner)
    private val mip = spinner(original.mip.toInt(), resource.mips.toInt() - 1)
    private val layer = spinner(original.layer.toInt(), maxOf(1L, resource.layers, resource.depth).toInt() - 1)
    private val sample = spinner()
    private val sampleControl = JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
        control(message("vision.sample"), sample)
        isVisible = false
    }
    private val stencil = JBCheckBox(message("vision.stencil"))
    private val before = JBCheckBox(message("vision.before", choice.event.id.toString()), original.before)
    private val options = JPanel(WrapLayout(FlowLayout.LEADING)).apply {
        if (resource.mips > 1) control(message("vision.mip"), mip)
        if (maxOf(resource.depth, resource.layers) > 1) control(message("vision.layer"), layer)
        add(sampleControl)
        if ("S8" in resource.format || "STENCIL" in resource.format) add(stencil)
        if (choice.access?.mode == AccessMode.MODIFY || choice.access?.mode == AccessMode.WRITE) add(before)
    }
    private val subresources = ActionLink(message("vision.subresources")) { event ->
        val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(options, null)
            .setRequestFocus(true).createPopup()
        Disposer.register(owner, popup)
        popup.showUnderneathOf(event.source as JComponent)
    }.apply { setDropDownLinkIcon() }
    private val zoom = ComboBox(arrayOf(message("vision.fit"), "100%", "200%", "400%", "800%"))
    private val channel = ComboBox(arrayOf("RGB", "R", "G", "B", "A"))
    private var compare = false
    private val x = spinner()
    private val y = spinner()
    private val status = JBLabel()
    private val value = JBLabel()
    private val history = PixelHistory(project, choice, owner)
    private val canvas = TextureCanvas(::select)
    private val scroll = JBScrollPane(canvas)
    private var adjusting = false
    private val level get() = mip.value as Int
    private fun extent(base: Long) = (base shr level).coerceAtLeast(1).toInt()
    private val columns get() = extent(resource.width)
    private val rows get() = extent(resource.height)
    private val point get() = Point(x.value as Int, y.value as Int)
    private val request get() = original.copy(
        mip = level.toLong(), layer = (layer.value as Int).toLong(), sample = sample.value as Int,
        stencil = stencil.isSelected, before = before.isSelected,
    )

    private fun zoomBy(delta: Int) {
        val target = (zoom.selectedIndex + delta).coerceIn(0, zoom.itemCount - 1)
        if (target != zoom.selectedIndex) zoom.selectedIndex = target
    }

    private fun updateOptions() {
        subresources.isVisible = options.components.any { it.isVisible }
        subresources.text = buildList {
            if (resource.mips > 1) add("${message("vision.mip")} $level")
            if (maxOf(resource.depth, resource.layers) > 1) add("${message("vision.layer")} ${layer.value}")
            if (sampleControl.isVisible) add("${message("vision.sample")} ${sample.value}")
            if (stencil.isSelected) add(stencil.text)
            if (before.parent != null && before.isSelected) add(before.text)
        }.joinToString(" · ").ifEmpty { message("vision.subresources") }
    }

    private fun actions(): JComponent {
        val group = DefaultActionGroup()
        group.add(DumbAwareAction.create(message("vision.zoomOut"), AllIcons.Graph.ZoomOut) { zoomBy(-1) })
        group.add(DumbAwareAction.create(message("vision.zoomIn"), AllIcons.Graph.ZoomIn) { zoomBy(1) })
        group.add(DumbAwareAction.create(message("vision.fit"), AllIcons.General.FitContent) { zoom.selectedIndex = 0 })
        if (!choice.before || choice.access?.mode == AccessMode.MODIFY) {
            group.add(object : ToggleAction(message("vision.diff"), null, AllIcons.Actions.Diff), DumbAware {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = compare && !before.isSelected && !stencil.isSelected
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    compare = state
                    refresh()
                }

                override fun update(e: AnActionEvent) {
                    super.update(e)
                    e.presentation.isEnabled = !before.isSelected && !stencil.isSelected
                }
            })
        }
        val manager = ActionManager.getInstance()
        val toolbar = manager.createActionToolbar("Slang.Texture", group, true)
        toolbar.targetComponent = canvas
        val menu = DefaultActionGroup(
            DumbAwareAction.create(message("vision.pick")) { select(point) },
            DumbAwareAction.create(message("vision.pixelHistory")) { history.load(request, point) },
        )
        canvas.addMouseListener(object : MouseAdapter() {
            private fun showMenu(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val position = canvas.pixelAt(e.point) ?: return
                x.value = position.x
                y.value = position.y
                manager.createActionPopupMenu("Slang.Texture.Popup", menu).component.show(canvas, e.x, e.y)
            }

            override fun mousePressed(e: MouseEvent) = showMenu(e)
            override fun mouseReleased(e: MouseEvent) = showMenu(e)
        })
        return toolbar.component
    }

    init {
        val toolbar = JPanel(WrapLayout(FlowLayout.LEADING)).apply {
            add(actions())
            zoom.accessibleContext.accessibleName = message("vision.zoom")
            channel.accessibleContext.accessibleName = message("vision.channel")
            add(zoom)
            add(channel)
            add(subresources)
        }
        val controls = JPanel(WrapLayout(FlowLayout.LEADING)).apply {
            control("X", this@TexturePanel.x)
            control("Y", this@TexturePanel.y)
            add(ActionLink(message("vision.pick")) { select(point) })
            add(ActionLink(message("vision.pixelHistory")) { history.load(request, point) })
            add(value)
        }
        add(toolbar, BorderLayout.NORTH)
        add(scroll)
        add(JPanel(BorderLayout()).apply {
            add(controls, BorderLayout.NORTH)
            add(history)
            add(JPanel(WrapLayout(FlowLayout.LEADING)).apply {
                add(JBLabel("${choice.site.path.substringAfterLast('/')} · #${choice.event.id} · ${resource.format}"))
                add(status)
            }, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        mip.addChangeListener { reset() }
        layer.addChangeListener { if (!adjusting) refresh() }
        sample.addChangeListener { if (!adjusting) refresh() }
        stencil.addActionListener { refresh() }
        before.addActionListener { refresh() }
        canvas.addMouseWheelListener {
            if (it.wheelRotation != 0) zoomBy(-it.wheelRotation.coerceIn(-1, 1))
            it.consume()
        }
        channel.addActionListener { refresh() }
        zoom.addActionListener {
            val view = canvas.view
            if (view?.texels != null && zoom.selectedIndex > 0 && view.values(point) != null) {
                display(view, point)
            } else refresh()
        }
        for (axis in listOf(x, y)) axis.addChangeListener {
            if (!adjusting) {
                picks.cancel()
                history.clear()
                canvas.selection = point
                value.text = canvas.view?.values(point).orEmpty()
            }
        }
        reset()
    }

    private fun reset() {
        adjusting = true
        val layers = maxOf(resource.layers.toInt(), extent(resource.depth))
        layer.model = SpinnerNumberModel(minOf(layer.value as Int, layers - 1), 0, layers - 1, 1)
        x.model = SpinnerNumberModel(columns / 2, 0, columns - 1, 1)
        y.model = SpinnerNumberModel(rows / 2, 0, rows - 1, 1)
        adjusting = false
        refresh()
    }

    private fun select(position: Point) {
        adjusting = true
        x.value = position.x
        y.value = position.y
        adjusting = false
        canvas.selection = position
        history.clear()
        picks.cancel()
        val local = canvas.view?.values(position)
        if (local != null) {
            value.text = local
            return
        }
        if (canvas.view?.texels != null) {
            refresh()
            return
        }
        val query = ReplayQuery(QueryKind.PICK, request, x = position.x, y = position.y)
        value.text = message("vision.reading")
        picks.load(choice, value::setText, {
            delay(90.milliseconds)
            choice.detail(project, query)
        }) { data ->
            value.text = data.rows.singleOrNull()?.cells?.joinToString("  ") ?: message("vision.unsupported")
        }
    }

    private fun refresh() {
        updateOptions()
        picks.cancel()
        history.clear()
        canvas.showImage(null)
        value.text = ""
        val item = request
        val width = columns
        val height = rows
        val pixel = point
        val component = channel.selectedIndex - 1
        val scale = zoom.selectedIndex
        channel.isEnabled = !item.stencil
        val paired = compare && !item.before && !item.stencil
        val raw = !item.stencil && (scale > 0 || component >= 0 || paired)
        val left = (pixel.x - 512).coerceIn(0, maxOf(0, width - 1024))
        val top = (pixel.y - 512).coerceIn(0, maxOf(0, height - 1024))
        status.text = message("vision.reading")
        images.load(choice, status::setText, {
            delay(120.milliseconds)
            if (!raw) {
                val preview = project.service<TexturePreviews>().load(choice.site.path, choice.fragment.digest, listOf(item))[item]
                val image = preview?.image ?: throw RenderDocException(preview?.failure ?: Failure.REPLAY)
                TextureView(image, width, height) to preview.samples
            } else {
                val data = choice.detail(project, ReplayQuery(QueryKind.TEXELS, item, x = left, y = top, compare = paired))
                withContext(Dispatchers.Default) {
                    val tile = data.tile ?: throw IOException()
                    if (component >= tile.spec.channels || paired && data.prior == null) throw RenderDocException(Failure.UNSUPPORTED)
                    val image = tile.display(component, data.prior)
                    TextureView(image, tile.spec.width, tile.spec.height, left, top, tile, data.prior) to null
                }
            }
        }) { (view, samples) ->
            if (samples != null && samples > 1 && !sampleControl.isVisible) {
                adjusting = true
                sample.model = SpinnerNumberModel(0, 0, samples - 1, 1)
                sampleControl.isVisible = true
                adjusting = false
                updateOptions()
            }
            display(view, point)
            status.text = if (view.width == width && view.height == height) "$width × $height"
                else message("vision.tile", left, top, view.width, view.height)
        }
    }

    private fun display(view: TextureView, pixel: Point) {
        val magnification = if (zoom.selectedIndex == 0) 0 else 1 shl (zoom.selectedIndex - 1)
        canvas.showImage(view, magnification)
        canvas.selection = pixel
        value.text = view.values(pixel).orEmpty()
        val viewport = scroll.viewport
        fun center(offset: Int, size: Int, extent: Int, visible: Int): Int {
            val scaled = size * magnification
            val position = offset.toLong() * scaled / extent - visible / 2
            return position.coerceIn(0, maxOf(0, scaled - visible).toLong()).toInt()
        }
        viewport.viewPosition = Point(
            center(pixel.x - view.x, view.image.width, view.width, viewport.width),
            center(pixel.y - view.y, view.image.height, view.height, viewport.height),
        )
    }
}
