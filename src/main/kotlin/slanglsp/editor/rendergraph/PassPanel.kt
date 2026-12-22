package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.GridLayout
import java.awt.event.HierarchyEvent
import java.io.IOException
import javax.swing.JPanel
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.FrameEdge
import slanglsp.renderdoc.IMAGE_BATCH
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.Preview
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayData
import slanglsp.renderdoc.ReplayQuery

internal class PassPanel(
    private val source: InspectionSession,
    private val event: Long,
    private val expanded: MutableSet<String>,
) : ReportPanel(source) {
    val overview = inspectorProperties { border = JBUI.Borders.empty(8, 12) }
    private val dispatch = inspectorProperties {}
    private val properties = inspectorProperties {}
    private val targets = linkedMapOf<Thumbnail, ImageRequest>()
    private var thumbnails: Job? = null
    private var loaded = false

    init {
        overview.add(dispatch)
        showContent(overview)
        scroll.viewport.addChangeListener { refreshImages() }
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) refreshImages()
        }
        onShow = {
            if (!loaded) runTask {
                val data = query(ReplayQuery(QueryKind.PIPELINE, event = event))
                currentCoroutineContext().ensureActive()
                display(data)
            }
        }
    }

    fun resource(link: FrameEdge, inspection: Inspection?, label: String, reveal: () -> Unit) {
        val request = inspection?.takeIf { it.issue == null }?.request
        val row = JPanel(BorderLayout(JBUI.scale(8), 0))
        if (request != null) {
            val picture = Thumbnail()
            picture.preferredSize = JBUI.size(52, 40)
            picture.accessibleContext.accessibleName = label
            targets[picture] = request
            row.add(picture, BorderLayout.WEST)
        }
        row.add(JPanel(BorderLayout()).apply {
            add(inspectorLink(label, link.access.resource, reveal), BorderLayout.NORTH)
            val info = listOfNotNull(link.access.bindingLabel(), inspection?.resource?.compactFormat())
                .filter(String::isNotBlank).joinToString(" · ")
            if (info.isNotBlank()) add(explanation(info))
        })
        overview.add(row)
    }

    fun target(inspection: Inspection, label: String, reveal: () -> Unit) {
        val request = inspection.request
        val data = inspection.resource
        val extent = "${inspection.width} × ${inspection.height}"
        overview.add(inspectorLink("$label · $extent", data.format, reveal))
        val pair = JPanel(GridLayout(1, 0, JBUI.scale(8), 0))
        fun image(before: Boolean) {
            val title = message(if (before) "graph.before" else "graph.after", event.toString())
            val picture = Thumbnail().apply {
                preferredSize = JBUI.size(96, 104)
                accessibleContext.accessibleName = title
            }
            targets[picture] = request.copy(before = before)
            pair.add(JPanel(BorderLayout()).apply {
                add(picture)
                add(JBLabel(title, javax.swing.SwingConstants.CENTER).apply { foreground = neutral }, BorderLayout.SOUTH)
            })
        }
        if (inspection.comparable) image(true)
        image(false)
        overview.add(pair)
        if (inspection.comparable) overview.add(explanation(message("graph.priorReplay", event.toString())))
    }

    private fun refreshImages() {
        thumbnails?.cancel()
        if (targets.isEmpty()) return
        val visible = targets.filterKeys { isShowing && it.isShowing && !it.visibleRect.isEmpty }
        for (label in targets.keys - visible.keys) label.preview = null
        val missing = visible.filterKeys { it.preview == null }
        if (missing.isEmpty()) return
        thumbnails = source.scope.launch {
            for (batch in missing.values.distinct().chunked(IMAGE_BATCH)) {
                val result = try {
                    source.previews(batch)
                } catch (_: IOException) {
                    return@launch
                }
                ensureActive()
                for ((label, request) in missing) {
                    if (request in result && label.isShowing && !label.visibleRect.isEmpty) {
                        label.preview = result[request]
                    }
                }
            }
        }
    }

    private fun display(data: ReplayData) {
        loaded = true
        status.text = if (data.properties.isEmpty() && data.groups == null) message("graph.noPipelineData") else ""
        data.groups?.let { groups ->
            dispatch.add(inspectorProperty(message("graph.dispatchGroups"), groups.toString()))
            val threads = data.threads?.takeIf { it.x > 0 && it.y > 0 && it.z > 0 }
            threads?.let { dispatch.add(inspectorProperty(message("graph.threadGroup"), it.toString())) }
            groups.invocations(threads)?.let { dispatch.add(inspectorProperty(message("graph.threadTotal"), it.toString())) }
        }
        for ((group, items) in data.properties.groupBy { it.group }) {
            val title = message("graph.pipeline.${group.name.lowercase()}")
            properties.add(inspectorSection(title, expanded) {
                inspectorProperties {
                    for ((_, label, values) in items) {
                        add(inspectorProperty(label, values.joinToString(" · ")))
                    }
                }
            })
        }
        if (properties.componentCount > 0) {
            val details = ActionLink(message("graph.stateDetails"))
            details.addActionListener {
                overview.remove(details)
                overview.add(properties)
                overview.revalidate()
                overview.repaint()
            }
            overview.add(details)
        }
        overview.revalidate()
        overview.repaint()
    }
}

internal class Thumbnail : JBLabel() {
    var preview: Preview? = null
        set(value) {
            field = value
            setToolTipText(value?.failure?.let { HtmlChunk.text(message("graph.noPreview")) })
            repaint()
        }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val image = preview?.image ?: return
        val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
        val w = (image.width * scale).toInt().coerceAtLeast(1)
        val h = (image.height * scale).toInt().coerceAtLeast(1)
        g.drawImage(image, (width - w) / 2, (height - h) / 2, w, h, null)
    }
}
