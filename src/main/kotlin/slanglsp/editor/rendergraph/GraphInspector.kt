package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.ResourceAccess

internal data class SourceJump(val path: String, val offset: Int, val label: String) {
    override fun toString() = label
}

internal data class InspectorRow(val text: String, val jump: SourceJump? = null)

internal class GraphInspector(
    private val project: Project,
    private val capture: String,
    private val fragment: RuntimeFragment,
    scene: GraphScene,
) : JPanel(BorderLayout()) {
    private val graph = scene.graph
    private val labels = scene.labels
    private val body = JPanel(VerticalLayout(7)).apply { border = JBUI.Borders.empty(10, 16) }
    private val scroll = JBScrollPane(body)
    private val expanded = mutableSetOf<String>()

    init {
        add(scroll, BorderLayout.CENTER)
        preferredSize = JBUI.size(100, 222)
        select(null, null)
    }

    private fun history(id: NodeId): JComponent {
        val list = JBList<InspectorRow>()
        list.accessibleContext.accessibleName = message("graph.details")
        list.setListData(rows(id, null).toTypedArray())
        list.cellRenderer = textListCellRenderer { row: InspectorRow? -> row?.text.orEmpty() }
        list.registerKeyboardAction(
            { list.selectedValue?.jump?.let(::open) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED,
        )
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index >= 0 && list.getCellBounds(index, index).contains(e.point)) {
                    list.model.getElementAt(index).jump?.let(::open)
                }
            }
        })
        return list
    }

    fun select(id: NodeId?, edge: FrameEdge?) {
        body.removeAll()
        if (id == null) {
            body.add(JBLabel(message("graph.select")).apply { foreground = neutral })
        } else {
            val node = graph.nodes.getValue(id)
            val inputs = graph.incoming[id].orEmpty()
            val outputs = graph.outgoing[id].orEmpty()
            val resource = node is FrameNode.Resource
            val level = edge?.confidence ?: if (edge == null && resource) {
                outputs.map { it.confidence }.distinct().singleOrNull()
            } else null
            val title = labels.names.getValue(id)
            body.add(JPanel(BorderLayout()).apply {
                add(JBLabel(title).apply { font = font.deriveFont(Font.BOLD, font.size2D + 2f) }, BorderLayout.WEST)
                if (resource) {
                    add(JBLabel(confidenceLabel(level)).apply { foreground = edgeColor(level) }, BorderLayout.EAST)
                }
            })
            val summary = when (node) {
                is FrameNode.Resource -> {
                    val data = node.description
                    listOfNotNull(
                        node.type(),
                        data?.takeIf { it.width > 0 }?.let { "${it.width} × ${it.height}" },
                        data?.takeIf { it.size > 0 && it.kind == "Buffer" }?.let { "${it.size} B" },
                        data?.compactFormat()?.ifBlank { null },
                    ).joinToString("  ·  ")
                }
                is FrameNode.Pass -> "#${node.event.id}  ·  ${message("graph.${node.kind}")}"
            }
            body.add(JBLabel(summary).apply { foreground = neutral })
            body.add(JPanel(GridLayout(1, 2, JBUI.scale(24), 0)).apply {
                val left = if (resource) message("graph.producers") else message("graph.inputs")
                val right = if (resource) message("graph.consumers") else message("graph.outputs")
                add(column(left, inputs, resource, edge))
                add(column(right, outputs, resource, edge))
            })
            if (node is FrameNode.Resource) {
                section(message("graph.resourceDetails")) {
                    JPanel(VerticalLayout(4)).apply {
                        add(JBLabel(node.id.resource))
                        if (!node.external) add(JBLabel(message("graph.generation", node.id.generation)))
                        val data = node.description
                        if (!data?.name.isNullOrBlank()) add(JBLabel(data.name))
                        if (!data?.format.isNullOrBlank()) add(JBLabel(data.format))
                        if (data != null && data.size > 0) add(JBLabel("${data.size} B"))
                    }
                }
            } else if (node is FrameNode.Pass) {
                section(message("graph.shaders")) {
                    JPanel(VerticalLayout(4)).apply {
                        for (key in node.event.shaders) {
                            val shader = fragment.versions.capture.analysis.shaders[key] ?: continue
                            val jump = entry(key)
                            val label = "${stageName(shader.stage)}  ·  ${shader.entry}"
                            add(if (jump == null) JBLabel(label) else sourceLink(label, jump))
                        }
                        if (node.event.pipeline.isNotBlank()) add(JBLabel(node.event.pipeline))
                    }
                }
            }
            section(message("graph.history")) { history(id) }
            section(message("graph.subresources")) {
                JPanel(VerticalLayout(4)).apply {
                    val data = (node as? FrameNode.Resource)?.description
                    if (data != null && data.mips > 0) add(JBLabel(message("graph.extent", data.mips, data.layers)))
                    for (link in inputs + outputs) {
                        val access = link.access
                        val region = access.region
                        val info = buildList {
                            add("#${link.operation.event}  ${labels.port(link)}")
                            if (access.view.isNotEmpty()) add(access.view)
                            if (region.mips > 0 && region.layers > 0) {
                                add(message("graph.slice", region.mip, region.layer))
                                add(message("graph.extent", region.mips, region.layers))
                            }
                            if (region.size > 0) add("${region.offset} + ${region.size} B")
                            if (access.stride > 0) add(message("graph.stride", access.stride))
                        }
                        add(JBLabel(info.joinToString("  ·  ")))
                    }
                }
            }
        }
        scroll.viewport.viewPosition = Point()
        body.revalidate()
        body.repaint()
    }

    private fun column(title: String, links: List<FrameEdge>, resource: Boolean, selected: FrameEdge?) =
        JPanel(VerticalLayout(4)).apply {
            add(JBLabel(title).apply { font = font.deriveFont(Font.BOLD) })
            if (links.isEmpty()) add(JBLabel("—").apply { foreground = neutral })
            for (link in links.sortedByDescending { it == selected }) {
                val op = link.operation
                val label = if (resource) "#${op.event}  ${labels.names.getValue(op)}"
                else labels.names.getValue(link.version)
                val site = fragment.declarations[link.access]
                val binding = link.access.bindingLabel()
                val description = listOfNotNull(site?.fact?.name, binding.ifBlank { null }).joinToString("  ·  ")
                add(JBLabel(label).apply {
                    if (link == selected) font = font.deriveFont(Font.BOLD)
                    setToolTipText(HtmlChunk.text(labels.tooltip(link)))
                })
                if (site != null) {
                    add(sourceLink(description, SourceJump(site.path, site.fact.offset, site.path)))
                } else if (description.isNotBlank()) {
                    add(JBLabel(description).apply { foreground = neutral })
                }
            }
        }

    private fun sourceLink(text: String, jump: SourceJump) = ActionLink("↗  $text") { open(jump) }.apply {
        setToolTipText(HtmlChunk.text(jump.path))
    }

    private fun section(title: String, create: () -> JComponent) {
        val section = JPanel(BorderLayout())
        val content by lazy(create)
        fun caption() = (if (title in expanded) "▾  " else "▸  ") + title
        val toggle = ActionLink(caption())
        toggle.addActionListener {
            if (expanded.remove(title)) {
                section.remove(content)
            } else {
                expanded.add(title)
                section.add(content, BorderLayout.CENTER)
            }
            toggle.text = caption()
            section.revalidate()
            section.repaint()
        }
        section.add(toggle, BorderLayout.NORTH)
        if (title in expanded) section.add(content, BorderLayout.CENTER)
        body.add(section)
    }

    fun navigate(id: NodeId) {
        val node = graph.nodes.getValue(id)
        val targets = if (node is FrameNode.Pass) {
            node.event.shaders.mapNotNull(::entry)
        } else {
            rows(id, null).mapNotNull { it.jump }
        }.distinctBy { it.path to it.offset }
        when (targets.size) {
            0 -> return
            1 -> open(targets.single())
            else -> JBPopupFactory.getInstance().createPopupChooserBuilder(targets)
                .setTitle(message("graph.open")).setItemChosenCallback(::open)
                .createPopup().showCenteredInCurrentWindow(project)
        }
    }

    internal fun descriptor(jump: SourceJump): OpenFileDescriptor? {
        if (project.isDisposed || project.service<RuntimeIndex>().snapshot.fragments[capture] !== fragment) return null
        val file = fragment.files[jump.path]?.file?.takeIf { it.isValid } ?: return null
        return OpenFileDescriptor(project, file, jump.offset)
    }

    private fun open(jump: SourceJump) {
        descriptor(jump)?.navigate(true)
    }

    private fun entry(key: String): SourceJump? {
        val shader = fragment.versions.capture.analysis.shaders[key] ?: return null
        val path = fragment.versions.matches[key]?.source ?: return null
        val offset = fragment.entryOffsets[key] ?: return null
        return SourceJump(path, offset, "${stageName(shader.stage)}  ·  ${shader.entry}  ·  $path")
    }

    internal fun rows(id: NodeId, edge: FrameEdge?): List<InspectorRow> = buildList {
        val node = graph.nodes.getValue(id)
        val adjacent = graph.incoming[id].orEmpty() + graph.outgoing[id].orEmpty()
        if (edge != null) {
            val event = (edge.from as? NodeId.Operation ?: edge.to as NodeId.Operation).event
            add(InspectorRow("${confidenceLabel(edge.confidence)}  ·  #$event  ·  ${edge.access.details()}"))
        }
        when (node) {
            is FrameNode.Pass -> {
                val event = node.event
                val type = message("graph.${node.kind}")
                add(InspectorRow("#${event.id}  ·  $type  ${event.pipeline}  ${event.renderPass}"))
                for (key in event.shaders) {
                    val shader = fragment.versions.capture.analysis.shaders[key] ?: continue
                    val jump = entry(key)
                    val label = "${stageName(shader.stage)}  ·  ${shader.entry}"
                    add(InspectorRow(jump?.let { "↗  ${it.label}" } ?: label, jump))
                }
                val byAccess = adjacent.groupBy { it.access }
                for (access in event.accesses) add(accessRow(event.id, access, byAccess[access].orEmpty()))
            }
            is FrameNode.Resource -> {
                val version = node.id
                val events = fragment.events[version.resource].orEmpty()
                val byEvent = adjacent.groupBy { (it.from as? NodeId.Operation ?: it.to as NodeId.Operation).event }
                val last = byEvent.keys.maxOrNull() ?: version.event
                val range = "#${version.event}–#$last"
                val generation = if (node.external) message("graph.external") else "v${version.generation}"
                val description = node.description
                val info = "${description?.name.orEmpty()}  ${description?.format.orEmpty()}"
                add(InspectorRow("${version.resource}  ·  $generation  ·  $info  $range"))
                for (event in events) {
                    if (event.id < version.event) continue
                    if (event.id > last) break
                    val local = byEvent[event.id].orEmpty().groupBy { it.access }
                    for (access in event.accesses) {
                        if (access.resource != version.resource) continue
                        if (access !in local && access.mode != AccessMode.BARRIER) continue
                        add(accessRow(event.id, access, local[access].orEmpty()))
                    }
                }
            }
        }
    }

    private fun accessRow(event: Long, access: ResourceAccess, edges: List<FrameEdge>): InspectorRow {
        val site = fragment.declarations[access]
        val jump = site?.let { SourceJump(it.path, it.fact.offset, "#$event  ${it.fact.name}  ·  ${it.path}") }
        val label = if (site == null) "#$event" else "↗  #$event  ${site.fact.name}"
        val level = edges.map { it.confidence }.distinct().singleOrNull()
        return InspectorRow("$label  ·  ${access.details()}  ·  ${confidenceLabel(level)}", jump)
    }
}

private fun ResourceAccess.details() = buildList {
    add(listOf(mode.name, evidence).filter { it.isNotBlank() }.joinToString("  "))
    add(resource)
    if (view.isNotEmpty()) add(view)
    bindingLabel().takeIf { it.isNotBlank() }?.let { add(it) }
    if (region.mips > 0 && region.layers > 0) add(message("graph.slice", region.mip, region.layer))
    if (region.size > 0) add("${region.offset} + ${region.size} B")
    if (stride > 0) add(message("graph.stride", stride))
}.joinToString("  ·  ")
