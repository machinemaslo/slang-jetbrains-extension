package slanglsp.editor.rendergraph

import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import javax.swing.JComponent
import javax.swing.JPanel
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.entryName
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode

/** Created only when the connections view is mounted for this selection. */
internal class ConnectionsPanel(
    private val model: GraphModel,
    private val expanded: MutableSet<String>,
    private val navigation: InspectorNavigation,
    node: FrameNode,
    edge: FrameEdge?,
) : JPanel(VerticalLayout(JBUI.scale(8))) {
    private val graph = model.graph
    private val fragment = model.fragment
    private val labels = model.labels

    init {
        border = JBUI.Borders.empty(12)
        val id = node.id
        val push = (node as? FrameNode.Resource)?.push
        val inputs = graph.incoming[id].orEmpty()
        val outputs = graph.outgoing[id].orEmpty()
        val resource = node is FrameNode.Resource
        if (node is FrameNode.Pass) {
            if (node.transfer) {
                for (line in labels.transferLines(node)) add(explanation(line))
            }
            val stages = node.shaders.asReversed().filter { it.inputs.isNotEmpty() }
            if (stages.isNotEmpty()) {
                section(message("graph.stageInputs")) {
                    inspectorProperties {
                        for ((_, stage, _, _, signatures) in stages) {
                            for (input in signatures) {
                                val type = input.type + if (input.components > 1) input.components.toString() else ""
                                add(inspectorProperty(stageName(stage), "${input.inputName()} · $type"))
                            }
                        }
                    }
                }
            }
        }
        add(JPanel(VerticalLayout(JBUI.scale(12))).apply {
            val left = if (resource) message("graph.producers") else message("graph.resourceInputs")
            val right = if (resource) message("graph.consumers") else message("graph.outputs")
            if (push == null && inputs.isNotEmpty()) add(column(left, inputs, resource, edge))
            if (outputs.isNotEmpty()) add(column(right, outputs, resource, edge))
        })
        if (node is FrameNode.Resource && push == null) {
            section(message("graph.resourceDetails")) {
                inspectorProperties {
                    add(inspectorProperty(message("graph.id"), node.id.resource))
                    if (!node.external) add(inspectorProperty(message("graph.generationLabel"), node.id.generation.toString()))
                    val data = node.description
                    if (!data?.name.isNullOrBlank()) add(inspectorProperty(message("graph.name"), data.name))
                    if (!data?.format.isNullOrBlank()) add(inspectorProperty(message("graph.format"), data.format))
                    if (data != null && data.size > 0) add(inspectorProperty(message("graph.size"), "${data.size} B"))
                }
            }
        } else if (node is FrameNode.Pass) {
            val imports = node.shaders.mapNotNull { it.source }.distinct().flatMap { path ->
                fragment.files[path]?.imports.orEmpty().map { (offset, name) ->
                    SourceJump(path, offset, "${path.substringAfterLast('/')}  ·  import $name")
                }
            }
            if (imports.isNotEmpty()) {
                add(inspectorHeading(message("graph.imports")))
                for (jump in imports) add(navigation.sourceLink(jump.label, jump))
            }
            if (node.event.shaders.isNotEmpty() || node.event.pipeline.isNotBlank()) section(message("graph.shaders")) {
                inspectorProperties {
                    for (key in node.event.shaders) {
                        val shader = fragment.frame.shaders[key] ?: continue
                        val jump = fragment.entryJump(key)
                        add(inspectorProperty(stageName(shader.stage), shader.entryName, jump?.let { { navigation.open(it) } }))
                    }
                    if (node.event.pipeline.isNotBlank()) add(inspectorProperty(message("graph.pipeline"), node.event.pipeline))
                }
            }
        }
        if (push == null && (inputs.isNotEmpty() || outputs.isNotEmpty())) section(message("graph.subresources")) {
            JPanel(VerticalLayout(JBUI.scale(4))).apply {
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

    private fun column(title: String, links: List<FrameEdge>, resource: Boolean, selected: FrameEdge?) =
        JPanel(VerticalLayout(JBUI.scale(4))).apply {
            add(inspectorHeading(title))
            for (link in links.sortedByDescending { it == selected }) {
                val op = link.operation
                val label = if (resource) "#${op.event}  ${labels.names.getValue(op)}"
                else labels.names.getValue(link.version)
                val site = fragment.declarations[link.access]
                val binding = link.access.bindingLabel()
                val description = listOfNotNull(site?.fact?.name, binding.ifBlank { null }).joinToString("  ·  ")
                add(connectionLink(label, labels.tooltip(link), link == selected) {
                    if (resource) navigation.reveal(op) else navigation.reveal(link)
                })
                if ((graph.nodes[op] as? FrameNode.Pass)?.transfer == true) {
                    if (link.access.clearValue.isNotBlank()) add(explanation(link.access.clearValue))
                    link.access.transferRange()?.let { add(explanation(it)) }
                    model.preserved[op]?.firstOrNull { it.access == link.access }?.let { prior ->
                        add(inspectorLink(message("graph.retained", prior.version.event.toString())) { navigation.reveal(prior.version) })
                    }
                }
                if (site != null) {
                    add(navigation.sourceLink(description, SourceJump(site.path, site.fact.offset, site.path)))
                } else if (description.isNotBlank()) {
                    add(explanation(description).apply { font = secondaryFont })
                }
                if (resource && fragment.byResource[link.access.resource]?.kind == "Buffer") {
                    fragment.entryJump(link.access.shader)?.let { jump ->
                        val name = fragment.frame.shaders.getValue(link.access.shader).entryName
                        add(navigation.sourceLink("${jump.path.substringAfterLast('/')} · $name()", jump))
                    }
                }
            }
        }

    private fun section(title: String, create: () -> JComponent) {
        add(inspectorSection(title, expanded, create = create))
    }
}
