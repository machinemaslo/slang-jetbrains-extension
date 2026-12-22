package slanglsp.editor.rendergraph

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.image.BufferedImage
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.SwingConstants
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.Preview

internal class ImagePanel(private val compact: Boolean = false) : JPanel(BorderLayout()) {
    var openEditor: ((Inspection, ImageRequest) -> Unit)? = null
    var changed: () -> Unit = {}
    var request: ImageRequest? = null
        private set
    private var image: BufferedImage? = null
    private val controls = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(8), JBUI.scale(2)))
    private val status = JBLabel("", SwingConstants.CENTER)
    private val sample = JSpinner()
    private val sampleTitle = JBLabel(message("graph.sample"))
    private val retry = ActionLink(message("graph.retry")) {
        status.text = ""
        changed()
    }
    val picture = TextureView(compact)
    private var selected: Inspection? = null

    init {
        picture.canvas.add(status, BorderLayout.CENTER)
        add(controls, BorderLayout.NORTH)
        add(picture, BorderLayout.CENTER)
        add(retry, BorderLayout.SOUTH)
        sampleTitle.labelFor = sample
        sample.addChangeListener {
            request?.let { update(it.copy(sample = sample.value as Int)) }
        }
        addHierarchyListener { changed() }
    }

    fun select(selection: Inspection?, initial: ImageRequest? = null) {
        selected = selection
        request = null
        image = null
        controls.removeAll()
        retry.isVisible = false
        status.text = ""
        if (selection != null) {
            val item = initial ?: selection.request
            val event = if (item.before) message("graph.before", item.event.toString())
            else message("graph.after", item.event.toString())
            controls.add(JBLabel(event))
            if (!compact) addSubresources(selection, item)
            else if (item.mip != 0L || item.layer != 0L) controls.add(JBLabel(message("graph.slice", item.mip, item.layer)))
            sampleTitle.isVisible = false
            sample.isVisible = false
            sample.model = SpinnerNumberModel(item.sample, 0, item.sample, 1)
            if (!compact) {
                controls.add(sampleTitle)
                controls.add(sample)
                controls.add(JBLabel(message("graph.display")).apply { foreground = neutral })
            }
            if (selection.partial) controls.add(JBLabel(message("graph.partial")))
            if (selection.issue == null) request = item.copy(large = true)
            else status.text = message("graph.issue.${selection.issue}")
            if (request != null && openEditor != null) {
                controls.add(ActionLink(message("graph.openTexture")) {
                    request?.let { openEditor?.invoke(selection, it) }
                })
            }
        }
        picture.reset(selection, request)
        revalidate()
        repaint()
        changed()
    }

    private fun addSubresources(selection: Inspection, initial: ImageRequest) {
        val item = selection.request
        val data = selection.resource
        val region = selection.region
        val volume = data.depth > 1
        val mipEnd = minOf(data.mips, item.mip + region.mips.coerceAtLeast(1)) - 1
        fun lastLayer(mip: Long): Long {
            if (volume) return maxOf(1L, data.depth shr mip.toInt()) - 1
            return minOf(data.layers, item.layer + region.layers.coerceAtLeast(1)) - 1
        }
        val layerEnd = lastLayer(item.mip)
        if (selection.issue != null || mipEnd <= item.mip && layerEnd <= item.layer) {
            controls.add(JBLabel(message("graph.slice", item.mip, item.layer)))
        } else {
            fun spinner(label: String, first: Long, last: Long): JSpinner {
                val control = JSpinner(SpinnerNumberModel(first, first, last, 1L))
                controls.add(JBLabel(label).apply { labelFor = control })
                controls.add(control)
                return control
            }
            val mip = spinner(message("graph.mip"), item.mip, mipEnd)
            mip.value = initial.mip
            val layer = spinner(message("graph.layer"), item.layer, lastLayer(initial.mip))
            layer.value = initial.layer
            mip.addChangeListener {
                val level = mip.value as Long
                val last = lastLayer(level)
                (layer.model as SpinnerNumberModel).maximum = last
                layer.value = minOf(layer.value as Long, last)
                request?.let { update(it.copy(mip = level, layer = layer.value as Long)) }
            }
            layer.addChangeListener {
                request?.let { update(it.copy(layer = layer.value as Long)) }
            }
        }
        if (selection.issue == null && data.format.startsWith("D") && "S8" in data.format) {
            controls.add(JBCheckBox(message("graph.stencil"), initial.stencil).apply {
                addActionListener { request?.let { update(it.copy(stencil = isSelected)) } }
            })
        }
    }

    private fun update(item: ImageRequest) {
        if (request == item) return
        request = item
        picture.reset(selected, item)
        image = null
        status.text = ""
        retry.isVisible = false
        picture.repaint()
        changed()
    }

    fun loading() {
        if (image == null) status.text = message("graph.loadingImage")
    }

    fun display(preview: Preview, thumbnail: Boolean = false) {
        if (thumbnail && (image != null || preview.image == null)) return
        if (preview.image != null) {
            image = preview.image
            picture.preview = preview.image
            (sample.model as SpinnerNumberModel).maximum = preview.samples - 1
            sampleTitle.isVisible = preview.samples > 1
            sample.isVisible = preview.samples > 1
        }
        val error = when (preview.failure) {
            null -> ""
            Failure.UNAVAILABLE, Failure.BINDINGS -> message("renderdoc.import.unavailable")
            Failure.UNSUPPORTED -> message("graph.unsupportedImage")
            Failure.CHANGED -> message("graph.unavailable")
            else -> message("graph.noPreview")
        }
        status.text = if (image == null) error else ""
        retry.isVisible = error.isNotEmpty()
        picture.repaint()
    }
}
