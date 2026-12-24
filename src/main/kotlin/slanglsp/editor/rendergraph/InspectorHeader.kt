package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JPanel
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.BufferSource
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId

internal class InspectorHeader(
    model: GraphModel,
    private val navigation: InspectorNavigation,
    private val pinPixel: (Pair<Int, Int>) -> Unit,
) : JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(4))) {
    private val graph = model.graph
    private val labels = model.labels
    private val fragment = model.fragment
    private val evidence = JPanel(VerticalLayout(JBUI.scale(4)))

    init {
        border = JBUI.Borders.empty(12)
    }

    fun group(group: DescriptorGroup) {
        removeAll()
        add(ActionLink(group.label()) { navigation.reveal(group.pass) }.apply {
            font = JBFont.regular().headingFont()
        }, BorderLayout.CENTER)
        add(inspectorProperties {
            add(explanation("#${group.pass.event}  ·  ${labels.names.getValue(group.pass)}"))
            add(evidence)
        }, BorderLayout.SOUTH)
    }

    fun display(node: FrameNode, edge: FrameEdge?, binding: BindingCard?, selection: Inspection?, record: BufferSource?) {
        removeAll()
        val id = node.id
        val buffer = binding?.preview
        val inputs = graph.incoming[id].orEmpty()
        val outputs = graph.outgoing[id].orEmpty()
        val resource = node is FrameNode.Resource
        val title = labels.names.getValue(id)
        val access = buffer?.link?.access ?: edge?.access ?: inputs.singleOrNull()?.access ?: outputs.singleOrNull()?.access
        val site = if (resource && access != null) fragment.declarations[access] else null
        val heading = when {
            record != null -> navigation.sourceLink(title, SourceJump(record.path, record.offset, record.type))
            site != null -> navigation.sourceLink(title, SourceJump(site.path, site.fact.offset, site.path))
            else -> JBLabel(title)
        }
        add(JBLabel(node.symbol()), BorderLayout.WEST)
        heading.font = JBFont.regular().headingFont()
        add(heading, BorderLayout.CENTER)
        val summary = when (node) {
            is FrameNode.Resource -> {
                val data = node.description
                listOfNotNull(
                    binding?.category ?: node.type(),
                    binding?.size,
                    binding?.footer,
                    selection?.let { "${it.width} × ${it.height}" },
                    data?.compactFormat()?.ifBlank { null },
                    data?.takeIf { binding == null && selection == null && it.size > 0 }
                        ?.let { "${message("graph.size")}: ${it.size} B" },
                    if (binding == null && node.id.generation > 0) "v${node.id.generation}" else null,
                ).joinToString("  ·  ")
            }
            is FrameNode.Pass -> {
                add(JBLabel("#${node.event.id}").apply {
                    font = graphCodeFont(secondaryFont.size2D)
                    foreground = neutral
                }, BorderLayout.EAST)
                message("graph.${node.kind}")
            }
        }
        add(inspectorProperties {
            if (node is FrameNode.Pass) border = JBUI.Borders.emptyLeft(24)
            if (binding != null) add(declarationLabel(binding.type, navigation::open))
            add(explanation(summary))
            if (edge != null) add(explanation(confidenceLabel(edge.confidence)))
            add(evidence)
        }, BorderLayout.SOUTH)
    }

    fun refreshEvidence(model: ShaderReviewModel?, selected: NodeId?, first: ReviewNote?) {
        evidence.removeAll()
        if (model == null) return
        val notes = model.byNode[selected].orEmpty()
        val changes = notes.mapNotNull { model.sources[it.shader]?.takeIf { shader -> shader.changed } }.distinct()
        if (changes.isNotEmpty()) {
            val focused = model.sources[first?.shader]?.takeIf { it in changes } ?: changes.first()
            val selector = if (changes.size == 1) null else ComboBox(changes.toTypedArray()).apply {
                accessibleContext.accessibleName = message("graph.shaderChange")
                selectedItem = focused
            }
            val title = if (selector == null) message("graph.changedShader", focused.label) else message("graph.sourceDiffers")
            evidence.add(finding(ReviewCategory.SHADER, title))
            if (selector != null) evidence.add(selector)
            evidence.add(inspectorLink(message("graph.compareShader")) {
                val shader = selector?.selectedItem as? ShaderReviewModel.Source ?: focused
                navigation.compare(shader)
            })
            evidence.add(explanation(message("graph.capturedValues")).apply { font = secondaryFont })
        }
        val note = first?.takeIf { it in notes && it.shader == null } ?: notes.firstOrNull { it.shader == null }
        if (note != null) {
            evidence.add(finding(note.category, note.description))
            if (first == note) note.pixel?.let(pinPixel)
            val other = note.related
            if (other != null) {
                val event = when (other) {
                    is NodeId.Operation -> other.event
                    is NodeId.Version -> other.event
                }
                evidence.add(inspectorLink(message("graph.related", event.toString())) { navigation.reveal(other) })
            }
        }
        evidence.isVisible = note != null || changes.isNotEmpty()
        evidence.revalidate()
        evidence.repaint()
    }

    private fun finding(category: ReviewCategory, description: String) = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        add(JBLabel(category).apply {
            setToolTipText(HtmlChunk.text(message(category.key)))
            verticalAlignment = javax.swing.SwingConstants.TOP
        }, BorderLayout.WEST)
        add(explanation(description).apply { foreground = JBColor.foreground() })
    }
}
