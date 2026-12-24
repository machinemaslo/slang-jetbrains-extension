package slanglsp.editor.rendergraph

import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.BufferSource
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.descriptorGroups
import slanglsp.renderdoc.PushBlock

internal class GraphInspector(
    private val project: Project,
    private val capture: String,
    private val model: GraphModel,
) : JPanel(BorderLayout()) {
    private val graph = model.graph
    private val labels = model.labels
    private val inspections = model.inspections
    var review: ShaderReviewModel? = null
    val views = InspectorViews()
    private val fragment = model.fragment
    val navigation = InspectorNavigation(project, capture, fragment)
    val image = ImagePanel(compact = true)
    private val header = InspectorHeader(model, navigation, image.picture::pinPixel)
    private val historyRows = InspectorHistory(graph, fragment)
    private var selected: NodeId? = null
    private var session: InspectionSession? = null
    private var canvas: GraphCanvas? = null
    private var passPanel: PassPanel? = null
    private val expanded = mutableSetOf<String>()

    init {
        add(header, BorderLayout.NORTH)
        add(views, BorderLayout.CENTER)
        minimumSize = JBUI.size(0, 80)
        preferredSize = JBUI.size(420, 600)
        select(null, null)
    }

    fun attach(session: InspectionSession, canvas: GraphCanvas): FramePanel {
        this.session = session
        this.canvas = canvas
        canvas.sampleChanged = { edge, values -> passPanel?.showValues(edge, values) }
        image.openEditor = { selection, request ->
            TextureFile(capture, fragment.digest, selection, request).open(project)
        }
        image.picture.session = session
        image.picture.clearHistory = { canvas.locateHistory(null) }
        image.picture.sourceFor = navigation::eventSource
        image.picture.locate = { event ->
            val id = NodeId.Operation(event)
            if (visible(id)) canvas.locateHistory(id)
            visible(id)
        }
        select(null, null)
        return FramePanel(session, fragment, graph, inspections, labels.names, canvas, navigation::eventSource)
    }

    private fun passOverview(session: InspectionSession, node: FrameNode.Pass): PassPanel {
        val overview = PassOverview(model, navigation, expanded, views, checkNotNull(canvas)) { id ->
            if (!views.supports(InspectorView.CONNECTIONS)) select(id, null)
            views.display(InspectorView.CONNECTIONS)
        }
        return overview.create(session, node, review).also { passPanel = it }
    }

    private fun visible(id: NodeId) = canvas?.containsCard(id) ?: graph.nodes.containsKey(id)

    private fun history(id: NodeId, edge: FrameEdge?) = EventHistory { event ->
        val pass = NodeId.Operation(event)
        if (visible(pass)) navigation.reveal(pass)
        visible(pass)
    }.apply {
        display(rows(id, edge).mapNotNull { row ->
            val event = row.event ?: return@mapNotNull null
            HistoryEntry(event, row.title, listOf(message("graph.details") to row.text),
                row.jump?.let { { navigation.open(it) } } ?: navigation.eventSource(event))
        })
        events.emptyText.text = message("graph.noEvents")
    }

    private fun bindings(pass: FrameNode.Pass, groups: Collection<DescriptorGroup>, slot: Int?) = DescriptorPanel(
        groups, labels, pass.event.accesses.filter { it.evidence == "Unbound" }, slot,
        session, inspections,
        source = { link ->
            fragment.declarations[link.access]?.let { site ->
                { navigation.open(SourceJump(site.path, site.fact.offset, site.fact.name)) }
            }
        },
        open = navigation::reveal,
    )

    fun selectGroup(group: DescriptorGroup, slot: Int?) {
        selected = group.pass
        passPanel = null
        views.reset()
        image.select(null)
        val pass = graph.nodes.getValue(group.pass) as FrameNode.Pass
        views.addView(InspectorView.BINDINGS, bindings(pass, listOf(group), slot))
        session?.let { views.addView(InspectorView.OVERVIEW) { passOverview(it, pass) } }
        views.present(InspectorView.BINDINGS)
        header.group(group)
        refreshEvidence()
        revalidate()
        repaint()
    }

    private fun imageView(id: NodeId.Version, edge: FrameEdge?) {
        views.addView(InspectorView.IMAGE, JPanel(BorderLayout()).apply {
            add(image)
            val flow = textureFlow(id, edge)
            add(flow, BorderLayout.SOUTH)
            image.picture.historyVisible = { flow.isVisible = !it }
        })
    }

    private fun fields(push: PushBlock, record: BufferSource?) {
        val fields = inspectorProperties {
            border = JBUI.Borders.empty(12)
            if (push.fields.isEmpty()) add(JBLabel(message("graph.noPipelineData")))
            for ((name, scalar, value, offset) in push.fields) {
                val member = name.substringBefore('.').substringBefore('[')
                val line = record?.fields?.get(member)?.let { labels.code.declaration(record.path, it) }
                add(fieldValue(line, name, scalar, value, offset, navigation::open))
            }
        }
        views.addView(InspectorView.FIELDS, inspectorScroll(fields))
    }

    private fun connections(node: FrameNode?, edge: FrameEdge?): JComponent {
        if (node == null) return JBLabel(message("graph.select")).apply {
            foreground = neutral
            border = JBUI.Borders.empty(12)
        }
        return inspectorScroll(ConnectionsPanel(model, expanded, navigation, node, edge))
    }

    private fun passViews(node: FrameNode.Pass, active: InspectionSession?) {
        if (node.event.descriptors.isNotEmpty()) {
            views.addView(InspectorView.BINDINGS) {
                val groups = graph.descriptorGroups(node, GraphView(GraphMode.FULL))
                bindings(node, groups.values, null)
            }
        }
        if (active != null && !node.transfer) {
            views.addView(InspectorView.OVERVIEW) { passOverview(active, node) }
        }
    }

    fun select(id: NodeId?, edge: FrameEdge?) {
        selected = id
        passPanel = null
        views.reset()
        val node = id?.let(graph.nodes::getValue)
        val resource = node as? FrameNode.Resource
        val selection = inspections.selected(id, edge)
        image.picture.historyVisible = {}
        image.select(selection)
        if (selection != null && id is NodeId.Version) imageView(id, edge)
        val binding = resource?.let { labels.bindingCard(it, edge) }
        val buffer = binding?.preview
        val active = session
        val push = resource?.push
        val record = push?.let { fragment.pushSources[it.shader to it.name] }
        if (push != null) fields(push, record)
        if (buffer != null && active != null) {
            views.addView(InspectorView.DATA) {
                BufferPanel(active, fragment, buffer, labels.code, navigation::open, checkNotNull(canvas)::showBuffer)
            }
        }
        views.addView(InspectorView.CONNECTIONS) { connections(node, edge) }
        if (node == null) {
            header.removeAll()
        } else {
            header.display(node, edge, binding, selection, record)
            refreshEvidence()
            if (node is FrameNode.Pass) passViews(node, active)
            if (push == null) views.addView(InspectorView.HISTORY) { history(node.id, edge) }
        }
        views.present(when {
            push != null -> InspectorView.FIELDS
            selection != null && id is NodeId.Version -> InspectorView.IMAGE
            buffer != null -> InspectorView.DATA
            id is NodeId.Operation && active != null -> InspectorView.OVERVIEW
            else -> InspectorView.CONNECTIONS
        })
        revalidate()
        repaint()
    }

    fun refreshEvidence(first: ReviewNote? = null) {
        header.refreshEvidence(review, selected, first)
    }

    private fun textureFlow(id: NodeId.Version, edge: FrameEdge?) = inspectorProperties {
        border = JBUI.Borders.empty(4, 12)
        if (edge != null) {
            val site = fragment.declarations[edge.access]
            val binding = edge.access.bindingLabel()
            if (site != null) {
                val title = listOf(site.fact.name, binding).filter(String::isNotBlank).joinToString(" · ")
                add(navigation.sourceLink(title, SourceJump(site.path, site.fact.offset, site.fact.name)))
            } else if (binding.isNotBlank()) add(explanation(binding))
        }
        val links = sequence {
            yieldAll(graph.incoming[id].orEmpty())
            if (edge != null && edge.from == id) yield(edge)
            yieldAll(graph.outgoing[id].orEmpty())
        }
        for (link in links.distinctBy { it.operation }.take(3)) {
            val port = labels.port(link)
            val suffix = if (port == labels.names[id]) "" else " · $port"
            val name = "${labels.names.getValue(link.operation)} #${link.operation.event}$suffix"
            val key = if (link.to == id) "graph.producedBy" else "graph.consumedBy"
            add(connectionLink(message(key, name), labels.tooltip(link), link == edge) { navigation.reveal(link.operation) })
        }
        graph.previous[id]?.let { other ->
            add(inspectorLink(message("graph.previousVersion", other.event.toString())) { navigation.reveal(other) })
        }
        graph.next[id]?.let { other ->
            add(inspectorLink(message("graph.nextVersion", other.event.toString())) { navigation.reveal(other) })
        }
    }

    fun navigate(id: NodeId) {
        val node = graph.nodes.getValue(id)
        val texture = (id as? NodeId.Version)?.let(inspections.cards::get)
        if (texture != null && texture.issue == null && image.openEditor != null) {
            image.openEditor?.invoke(texture, texture.request.copy(large = true))
            return
        }
        if (node is FrameNode.Resource) {
            if (selected != id) select(id, null)
            if (node.description?.kind == "Buffer") views.display(InspectorView.DATA)
            return
        }
        if (node is FrameNode.Pass) {
            fragment.eventJump(node.event.id)?.let(navigation::open)
        }
    }

    fun rows(id: NodeId, edge: FrameEdge?) = historyRows.rows(id, edge)
}
