package slanglsp.editor.rendergraph

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind

/** Build the overview when selected; PassPanel owns replay and thumbnail lifetimes. */
internal class PassOverview(
    private val model: GraphModel,
    private val navigation: InspectorNavigation,
    private val expanded: MutableSet<String>,
    private val views: InspectorViews,
    private val canvas: GraphCanvas,
    private val showConnections: (NodeId) -> Unit,
) {
    private val graph = model.graph
    private val labels = model.labels
    private val fragment = model.fragment
    private val inspections = model.inspections

    fun create(session: InspectionSession, node: FrameNode.Pass, review: ShaderReviewModel?) =
        PassPanel(session, node.event.id, expanded) { groups ->
            if (node.kind == OperationKind.COMPUTE) canvas.showDispatch(node.id, groups)
        }.apply {
            sources(node, review)
            val inputs = graph.incoming[node.id].orEmpty()
            val outputs = graph.outgoing[node.id].orEmpty()
            resources(message("graph.inputs"), inputs)
            val primary = outputs.firstOrNull { it.access.evidence == "ColorTarget" } ?: outputs.firstOrNull()
            resources(message("graph.outputs"), outputs, primary)
            consumers(outputs)
            val previous = model.previousPass[node.id]
            if (previous != null && previous.pipeline.isNotBlank() && node.event.pipeline.isNotBlank() &&
                previous.pipeline != node.event.pipeline
            ) {
                overview.add(inspectorLink(message("graph.pipelineChange", previous.id.toString())) {
                    navigation.reveal(NodeId.Operation(previous.id))
                })
            }
        }

    private fun PassPanel.sources(node: FrameNode.Pass, review: ShaderReviewModel?) {
        val singleCompute = node.kind == OperationKind.COMPUTE && node.shaders.size == 1
        val sources = section()
        for ((key, stage, entryName) in node.shaders) {
            val jump = fragment.entryJump(key)
            val changed = review?.sources?.get(key)?.takeIf { it.changed }
            val file = (jump?.path ?: changed?.path)?.substringAfterLast('/')?.substringAfterLast('\\') ?: entryName
            val label = if (singleCompute) file else "${stageName(stage)} · $file"
            val source = if (jump == null) JBLabel(label) else navigation.sourceLink(label, jump)
            source.font = graphCodeFont(inspectorFont.size2D)
            sources.add(source)
        }
        if (views.supports(InspectorView.BINDINGS)) {
            sources.add(inspectorLink(message("graph.bindings")) { views.display(InspectorView.BINDINGS) })
        }
    }

    private fun PassPanel.resources(title: String, links: List<FrameEdge>, primary: FrameEdge? = null) {
        if (links.isEmpty()) return
        val group = section(title)
        val ordered = listOfNotNull(primary).asSequence() + links.asSequence().filterNot { it === primary }
        for (link in ordered.take(4)) {
            val name = labels.names.getValue(link.version)
            val variable = labels.port(link)
            val label = if (name == variable) name else "$variable · $name"
            val inspection = inspections.edges[link]
            if (link === primary && inspection != null && inspection.issue == null) {
                target(group, inspection, label) { navigation.reveal(link) }
                if (inspection.comparable) group.add(inspectorLink(message("graph.compareImages")) {
                    navigation.compare(inspection)
                })
            } else {
                val resource = graph.nodes.getValue(link.version) as FrameNode.Resource
                val values = resource.push?.fields?.take(3)?.map {
                    bindingValue(it.name, it.value, it.offset, it.scalar)
                } ?: canvas.sampleFor(link)
                resource(group, link, inspection, label, resource.symbol(), values) { navigation.reveal(link) }
            }
        }
        if (links.size > 4) group.add(inspectorLink(message("graph.moreConnections", links.size - 4)) {
            showConnections(links.first().operation)
        })
    }

    private fun PassPanel.consumers(outputs: List<FrameEdge>) {
        val readers = outputs.flatMap { graph.outgoing[it.version].orEmpty() }.distinctBy { it.operation }
        if (readers.isNotEmpty()) {
            val group = section(message("graph.usedBy"))
            fun consumer(reader: FrameEdge): ActionLink {
                val event = reader.operation
                val name = "${labels.names.getValue(event)} #${event.event}"
                return inspectorLink(name, labels.tooltip(reader)) { navigation.reveal(event) }.apply {
                    icon = graph.nodes.getValue(event).symbol()
                    iconTextGap = JBUI.scale(8)
                }
            }
            for (reader in readers.take(3)) group.add(consumer(reader))
            if (readers.size > 3) group.add(inspectorSection(message("graph.moreConsumers", readers.size - 3),
                expanded, "consumers") {
                inspectorProperties { for (reader in readers.drop(3)) add(consumer(reader)) }
            })
        }
    }
}
