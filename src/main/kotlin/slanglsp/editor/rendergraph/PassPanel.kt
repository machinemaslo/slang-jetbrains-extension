package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.GridLayout
import java.awt.event.HierarchyEvent
import java.io.IOException
import javax.swing.JPanel
import javax.swing.SwingConstants
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.FrameEdge
import slanglsp.renderdoc.Dimensions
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
    private val onDispatch: (Dimensions) -> Unit,
) : ReportPanel(source) {
    val overview = inspectorProperties { border = JBUI.Borders.empty(4, 12, 12, 12) }
    private val samples = mutableMapOf<FrameEdge, JPanel>()
    private val targets = linkedMapOf<Thumbnail, ImageRequest>()
    private var thumbnails: Job? = null
    private var loaded = false

    init {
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

    fun section(title: String? = null): JPanel = JPanel(VerticalLayout(JBUI.scale(6))).apply {
        if (title != null) {
            border = JBUI.Borders.emptyTop(8)
            add(inspectorHeading(title))
        }
        overview.add(this)
    }

    fun resource(
        group: JPanel, link: FrameEdge, inspection: Inspection?, label: String, symbol: CardSymbol,
        values: List<BindingValue>, reveal: () -> Unit,
    ) {
        val request = inspection?.takeIf { it.issue == null }?.request
        val row = JPanel(BorderLayout(JBUI.scale(8), 0))
        if (request != null) {
            val picture = Thumbnail()
            picture.preferredSize = JBUI.size(52, 40)
            picture.accessibleContext.accessibleName = label
            targets[picture] = request
            row.add(picture, BorderLayout.WEST)
        } else {
            row.add(JBLabel(symbol).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
        }
        row.add(JPanel(VerticalLayout(JBUI.scale(4))).apply {
            add(inspectorLink(label, link.access.resource, reveal).apply {
                foreground = JBColor.foreground()
            })
            if (symbol == CardSymbol.BUFFER || values.isNotEmpty()) {
                val fields = JPanel(VerticalLayout(JBUI.scale(4)))
                samples[link] = fields
                add(fields)
                showValues(link, values)
            }
        })
        group.add(row)
    }

    fun showValues(link: FrameEdge, values: List<BindingValue>) {
        val fields = samples[link] ?: return
        fields.removeAll()
        val face = graphCodeFont(inspectorFont.size2D)
        for (value in values.take(3)) {
            val row = JPanel(GridLayout(1, 0, JBUI.scale(8), 0))
            if (value.value != null) {
                val label = value.record?.let { "[$it].${value.name}" } ?: value.name
                row.add(explanation(label).apply { font = face })
            }
            row.add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                value.color?.let { add(valueSwatch(it, value.text), BorderLayout.WEST) }
                add(explanation(value.value ?: value.name).apply {
                    foreground = JBColor.foreground()
                    font = face
                    accessibleContext.accessibleName = value.text
                })
            })
            fields.add(row)
        }
        fields.revalidate()
        fields.repaint()
    }

    fun target(group: JPanel, inspection: Inspection, label: String, reveal: () -> Unit) {
        val request = inspection.request
        val data = inspection.resource
        val extent = "${inspection.width} × ${inspection.height}"
        group.add(inspectorLink("$label · $extent", data.format, reveal))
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
                add(JBLabel(title, SwingConstants.CENTER).apply {
                    font = secondaryFont
                    foreground = neutral
                }, BorderLayout.SOUTH)
            })
        }
        if (inspection.comparable) image(true)
        image(false)
        group.add(pair)
        if (inspection.comparable) group.add(explanation(message("graph.priorReplay", event.toString())))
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
            onDispatch(groups)
            val threads = data.threads?.takeIf { it.x > 0 && it.y > 0 && it.z > 0 }
            overview.add(inspectorSection(message("graph.dispatchSummary", groups.toString()), expanded, "dispatch") {
                inspectorMetrics(buildList {
                    add(message("graph.dispatchGroups") to groups.toString())
                    threads?.let { add(message("graph.threadGroup") to it.toString()) }
                    groups.invocations(threads)?.let { add(message("graph.threadTotal") to it.toString()) }
                })
            })
        }
        if (data.properties.isNotEmpty()) {
            overview.add(inspectorSection(message("graph.stateDetails"), expanded) {
                inspectorProperties {
                    for ((group, items) in data.properties.groupBy { it.group }) {
                        val title = message("graph.pipeline.${group.name.lowercase()}")
                        add(inspectorSection(title, expanded) {
                            inspectorProperties {
                                for ((_, label, values) in items) {
                                    add(inspectorProperty(label, values.joinToString(" · ")))
                                }
                            }
                        })
                    }
                }
            })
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
