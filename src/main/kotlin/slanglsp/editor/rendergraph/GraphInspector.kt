package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.JBColor
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Font
import java.awt.Point
import javax.swing.JPanel
import javax.swing.JComponent
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.descriptorGroups
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.ResourceAccess

internal data class SourceJump(val path: String, val offset: Int, val label: String) {
    override fun toString() = label
}

internal data class InspectorRow(val text: String, val jump: SourceJump? = null, val event: Long? = null, val title: String = "")

internal class GraphInspector(
    private val project: Project,
    private val capture: String,
    private val fragment: RuntimeFragment,
    scene: GraphScene,
) : JPanel(BorderLayout()) {
    private val graph = scene.graph
    private val labels = scene.labels
    private val inspections = scene.inspections
    var review: ShaderReviewModel? = null
    val views = InspectorViews()
    private val header = JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(8, 12) }
    val image = ImagePanel(compact = true)
    private val preserved = graph.preserved.groupBy { it.to }
    private val previousPass = graph.nodes.values.filterIsInstance<FrameNode.Pass>()
        .filter { it.kind == OperationKind.DRAW || it.kind == OperationKind.COMPUTE }
        .groupBy { it.kind }.values.flatMap { passes ->
            passes.zipWithNext { previous, current -> current.id to previous.event }
        }.toMap()
    private val evidence = JPanel(VerticalLayout(JBUI.scale(4)))
    private var selected: NodeId? = null
    private var session: InspectionSession? = null
    private var bufferPreview: (FrameEdge, ByteArray) -> Unit = { _, _ -> }

    fun attach(session: InspectionSession, canvas: GraphCanvas): FramePanel {
        this.session = session
        bufferPreview = canvas::showBuffer
        image.openEditor = { selection, request ->
            TextureFile(capture, fragment.digest, selection, request).open(project)
        }
        image.picture.session = session
        image.picture.clearHistory = { canvas.locateHistory(null) }
        visible = canvas::containsCard
        image.picture.sourceFor = ::eventSource
        image.picture.locate = { event ->
            val id = NodeId.Operation(event)
            if (visible(id)) canvas.locateHistory(id)
            visible(id)
        }
        select(null, null)
        return FramePanel(session, fragment, graph, inspections, labels.names, canvas, ::eventSource)
    }

    private fun pipeline(session: InspectionSession, node: FrameNode.Pass) =
        PassPanel(session, node.event.id, expanded).apply {
            for (key in node.event.shaders) {
                val shader = fragment.versions.capture.analysis.shaders[key] ?: continue
                val jump = entry(key)
                val label = "${stageName(shader.stage)} · ${jump?.path?.substringAfterLast('/') ?: shader.entry}"
                overview.add(if (jump == null) JBLabel(label) else sourceLink(label, jump))
            }
            val outputs = graph.outgoing[node.id].orEmpty()
            val primary = outputs.firstOrNull { it.access.evidence == "ColorTarget" } ?: outputs.firstOrNull()
            val output = primary?.let { inspections.edges[it] }
            if (primary != null && output != null && output.issue == null) {
                target(output, labels.names.getValue(primary.version)) { reveal(primary.version) }
                if (output.comparable) overview.add(ActionLink(message("graph.compareImages")) {
                    if (project.service<RuntimeIndex>().snapshot.fragments[capture] === fragment) {
                        TextureFile(capture, fragment.digest, output, output.request.copy(large = true), compare = true)
                            .open(project)
                    }
                })
            }
            val previous = previousPass[node.id]
            if (previous != null && previous.pipeline.isNotBlank() && node.event.pipeline.isNotBlank() &&
                previous.pipeline != node.event.pipeline
            ) {
                overview.add(ActionLink(message("graph.pipelineChange", previous.id.toString())) {
                    reveal(NodeId.Operation(previous.id))
                })
            }
            fun resources(title: String, links: List<FrameEdge>) {
                if (links.isEmpty()) return
                overview.add(inspectorHeading(title))
                for (link in links.take(4)) {
                    resource(link, inspections.edges[link], labels.names.getValue(link.version)) {
                        reveal(link.version)
                    }
                }
                if (links.size > 4) overview.add(ActionLink(message("graph.moreStages", links.size - 4)) {
                    views.display(message("graph.connections"))
                })
            }
            resources(message("graph.resourceInputs"), graph.incoming[node.id].orEmpty())
            resources(message("graph.outputs"), outputs.filterNot { it == primary && output != null && output.issue == null })
            if (node.event.descriptors.isNotEmpty()) overview.add(ActionLink(message("graph.bindings")) {
                views.display(message("graph.bindings"))
            })
        }
    var reveal: (NodeId) -> Unit = {}
    private var visible: (NodeId) -> Boolean = graph.nodes::containsKey
    private val body = JPanel(VerticalLayout(JBUI.scale(8))).apply { border = JBUI.Borders.empty(12, 16) }
    private val scroll = JBScrollPane(body)
    private val expanded = mutableSetOf<String>()

    init {
        add(header, BorderLayout.NORTH)
        add(views, BorderLayout.CENTER)
        minimumSize = JBUI.size(0, 80)
        preferredSize = JBUI.size(420, 600)
        select(null, null)
    }

    private fun eventSource(event: Long): (() -> Unit)? {
        val id = NodeId.Operation(event)
        val pass = graph.nodes[id] as? FrameNode.Pass ?: return null
        if (pass.event.shaders.none { entry(it) != null }) return null
        return { navigate(id) }
    }

    private fun history(id: NodeId, edge: FrameEdge?) = EventHistory { event ->
        val pass = NodeId.Operation(event)
        if (visible(pass)) reveal(pass)
        visible(pass)
    }.apply {
        display(rows(id, edge).mapNotNull { row ->
            val event = row.event ?: return@mapNotNull null
            HistoryEntry(event, row.title, listOf(message("graph.details") to row.text),
                row.jump?.let { { open(it) } } ?: eventSource(event))
        })
        events.emptyText.text = message("graph.noEvents")
    }

    private fun bindings(pass: FrameNode.Pass, groups: Collection<DescriptorGroup>, slot: Int?) = DescriptorPanel(
        groups, labels, pass.event.accesses.filter { it.evidence == "Unbound" }, slot,
        session, inspections,
        source = { link ->
            fragment.declarations[link.access]?.let { site ->
                { open(SourceJump(site.path, site.fact.offset, site.fact.name)) }
            }
        },
        open = { reveal(it.version) },
    )

    fun selectGroup(group: DescriptorGroup, slot: Int?) {
        selected = group.pass
        views.reset()
        image.select(null)
        body.removeAll()
        val pass = graph.nodes.getValue(group.pass) as FrameNode.Pass
        views.addView(message("graph.bindings"), bindings(pass, listOf(group), slot))
        session?.let { views.addView(message("graph.pipeline"), pipeline(it, pass)) }
        views.present()
        header.removeAll()
        header.add(ActionLink(group.label()) { reveal(group.pass) }, BorderLayout.CENTER)
        header.add(JBLabel("#${group.pass.event}  ·  ${labels.names.getValue(group.pass)}"), BorderLayout.SOUTH)
        revalidate()
        repaint()
    }

    fun select(id: NodeId?, edge: FrameEdge?) {
        selected = id
        views.reset()
        header.removeAll()
        body.removeAll()
        val selection = inspections.selected(id, edge)
        image.picture.historyVisible = {}
        image.select(selection)
        if (selection != null && id is NodeId.Version) {
            views.addView(message("graph.image"), JPanel(BorderLayout()).apply {
                add(image)
                val flow = textureFlow(id, edge)
                add(flow, BorderLayout.SOUTH)
                image.picture.historyVisible = { flow.isVisible = !it }
            })
        }
        val binding = (graph.nodes[id] as? FrameNode.Resource)?.let { labels.bindingCard(it, edge) }
        val buffer = binding?.preview
        val active = session
        val push = (graph.nodes[id] as? FrameNode.Resource)?.push
        val record = push?.let { fragment.pushSources[it.shader to it.name] }
        if (push != null) {
            val fields = inspectorProperties {
                border = JBUI.Borders.empty(12)
                if (push.fields.isEmpty()) add(JBLabel(message("graph.noPipelineData")))
                for ((name, scalar, value, offset) in push.fields) {
                    val member = name.substringBefore('.').substringBefore('[')
                    val line = record?.fields?.get(member)?.let { labels.code.declaration(record.path, it) }
                    add(fieldValue(line, name, scalar, value, offset, ::open))
                }
            }
            views.addView((graph.nodes[id] as FrameNode.Resource).type(), JBScrollPane(fields))
        }
        if (buffer != null && active != null) {
            views.addView(message("graph.buffer")) { BufferPanel(active, fragment, buffer, labels.code, ::open, bufferPreview) }
        }
        views.addView(message("graph.connections"), scroll)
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
            val access = buffer?.link?.access ?: edge?.access ?: inputs.singleOrNull()?.access ?: outputs.singleOrNull()?.access
            val site = if (resource && access != null) fragment.declarations[access] else null
            val heading = when {
                record != null -> sourceLink(title, SourceJump(record.path, record.offset, record.type))
                site != null -> sourceLink(title, SourceJump(site.path, site.fact.offset, site.path))
                else -> JBLabel(title)
            }
            header.add(heading.apply {
                font = JBFont.h3().asBold()
            }, BorderLayout.CENTER)
            val summary = when (node) {
                is FrameNode.Resource -> {
                    val data = node.description
                    listOfNotNull(
                        binding?.category ?: node.type(),
                        binding?.size,
                        binding?.footer,
                        selection?.let { "${it.width} × ${it.height}" },
                        data?.compactFormat()?.ifBlank { null },
                        data?.takeIf { binding == null && it.size > 0 }?.let { "${message("graph.size")}: ${it.size} B" },
                        if (binding == null && node.id.generation > 0) "v${node.id.generation}" else null,
                    ).joinToString("  ·  ")
                }
                is FrameNode.Pass -> "#${node.event.id}  ·  ${message("graph.${node.kind}")}"
            }
            header.add(inspectorProperties {
                if (binding != null) add(declarationLabel(binding.type, ::open))
                add(explanation(summary))
                if (edge != null) add(explanation(confidenceLabel(level)))
                add(evidence)
            }, BorderLayout.SOUTH)
            refreshEvidence()
            if (node is FrameNode.Pass) {
                if (node.transfer) {
                    for (line in labels.transferLines(node)) body.add(explanation(line))
                }
                val stages = node.shaders.asReversed().filter { it.inputs.isNotEmpty() }
                if (stages.isNotEmpty()) {
                    section(message("graph.stageInputs")) {
                        inspectorProperties {
                            for ((stage, _, _, signatures) in stages) {
                                for (input in signatures) {
                                    val type = input.type + if (input.components > 1) input.components.toString() else ""
                                    add(inspectorProperty(stageName(stage), "${input.inputName()} · $type"))
                                }
                            }
                        }
                    }
                }
            }
            body.add(JPanel(VerticalLayout(JBUI.scale(12))).apply {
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
                    body.add(inspectorHeading(message("graph.imports")))
                    for (jump in imports) body.add(sourceLink(jump.label, jump))
                }
                if (node.event.shaders.isNotEmpty() || node.event.pipeline.isNotBlank()) section(message("graph.shaders")) {
                    inspectorProperties {
                        for (key in node.event.shaders) {
                            val shader = fragment.versions.capture.analysis.shaders[key] ?: continue
                            val jump = entry(key)
                            add(inspectorProperty(stageName(shader.stage), shader.entry, jump?.let { { open(it) } }))
                        }
                        if (node.event.pipeline.isNotBlank()) add(inspectorProperty(message("graph.pipeline"), node.event.pipeline))
                    }
                }
            }
            val pass = if (push != null) graph.nodes[outputs.single().to] as? FrameNode.Pass else node as? FrameNode.Pass
            if (node is FrameNode.Pass && node.event.descriptors.isNotEmpty()) {
                val groups = graph.descriptorGroups(node, GraphView(GraphMode.FULL))
                views.addView(message("graph.bindings")) { bindings(node, groups.values, null) }
                body.add(ActionLink(message("graph.bindings")) { views.display(message("graph.bindings")) })
            }
            if (pass != null && active != null) {
                views.addView(message("graph.pipeline")) { pipeline(active, pass) }
                if (pass.shaders.isNotEmpty()) {
                    body.add(ActionLink(message("graph.inspectPipeline")) { views.display(message("graph.pipeline")) })
                }
            }
            if (push == null) views.addView(message("graph.history")) { history(id, edge) }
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
        views.present(when {
            push != null -> null
            selection != null && id is NodeId.Version -> message("graph.image")
            active != null && (graph.nodes[id] as? FrameNode.Pass)?.kind in setOf(OperationKind.DRAW, OperationKind.COMPUTE) ->
                message("graph.pipeline")
            buffer != null -> message("graph.buffer")
            else -> message("graph.connections")
        })
        scroll.viewport.viewPosition = Point()
        revalidate()
        repaint()
    }

    fun refreshEvidence(first: ReviewNote? = null) {
        evidence.removeAll()
        val model = review ?: return
        val notes = model.byNode[selected].orEmpty()
        val note = first?.takeIf { it in notes } ?: notes.firstOrNull()
        if (note != null) {
            evidence.add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                add(JBLabel(note.category).apply {
                    setToolTipText(HtmlChunk.text(message(note.category.key)))
                    verticalAlignment = javax.swing.SwingConstants.TOP
                }, BorderLayout.WEST)
                add(explanation(note.description).apply { foreground = JBColor.foreground() })
            })
            if (first == note) note.pixel?.let(image.picture::pinPixel)
            val other = note.related
            if (other != null) {
                val event = when (other) {
                    is NodeId.Operation -> other.event
                    is NodeId.Version -> other.event
                }
                evidence.add(ActionLink(message("graph.related", event.toString())) { reveal(other) })
            }
            val shader = model.sources[note.shader ?: notes.firstOrNull { it.shader != null }?.shader]
            if (shader?.changed == true) evidence.add(ActionLink(message("graph.compareShader")) {
                if (project.service<RuntimeIndex>().snapshot.fragments[capture] === fragment) shader.compare(project)
            })
        }
        evidence.isVisible = note != null
        evidence.revalidate()
        evidence.repaint()
    }

    private fun textureFlow(id: NodeId.Version, edge: FrameEdge?) = inspectorProperties {
        border = JBUI.Borders.empty(4, 12)
        if (edge != null) {
            val site = fragment.declarations[edge.access]
            val binding = edge.access.bindingLabel()
            if (site != null) add(sourceLink(listOf(site.fact.name, binding).filter(String::isNotBlank).joinToString(" · "),
                SourceJump(site.path, site.fact.offset, site.fact.name)))
            else if (binding.isNotBlank()) add(explanation(binding))
        }
        val links = graph.incoming[id].orEmpty() + graph.outgoing[id].orEmpty().sortedByDescending { it == edge }
        for (link in links.distinctBy { it.operation }.take(3)) {
            val name = "${labels.names.getValue(link.operation)} #${link.operation.event}"
            val key = if (link.to == id) "graph.producedBy" else "graph.consumedBy"
            add(inspectorLink(message(key, name), labels.tooltip(link)) { reveal(link.operation) })
        }
        graph.previous[id]?.let { other ->
            add(ActionLink(message("graph.previousVersion", other.event.toString())) { reveal(other) })
        }
        graph.next[id]?.let { other ->
            add(ActionLink(message("graph.nextVersion", other.event.toString())) { reveal(other) })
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
                val target = if (resource) op else link.version
                add(ActionLink(label) { reveal(target) }.apply {
                    if (link == selected) font = font.deriveFont(Font.BOLD)
                    setToolTipText(HtmlChunk.text(labels.tooltip(link)))
                })
                if ((graph.nodes[op] as? FrameNode.Pass)?.transfer == true) {
                    if (link.access.clearValue.isNotBlank()) add(explanation(link.access.clearValue))
                    link.access.transferRange()?.let { add(explanation(it)) }
                    preserved[op]?.firstOrNull { it.access == link.access }?.let { prior ->
                        add(ActionLink(message("graph.retained", prior.version.event.toString())) { reveal(prior.version) })
                    }
                }
                if (site != null) {
                    add(sourceLink(description, SourceJump(site.path, site.fact.offset, site.path)))
                } else if (description.isNotBlank()) {
                    add(JBLabel(description).apply { foreground = neutral })
                }
                if (resource && fragment.byResource[link.access.resource]?.kind == "Buffer") {
                    entry(link.access.shader)?.let { jump ->
                        val shader = fragment.versions.capture.analysis.shaders.getValue(link.access.shader)
                        val name = shader.sourceEntry.ifBlank { shader.entry }
                        add(sourceLink("${jump.path.substringAfterLast('/')} · $name()", jump))
                    }
                }
            }
        }

    private fun sourceLink(text: String, jump: SourceJump) = inspectorLink(text, jump.path) { open(jump) }

    private fun section(title: String, create: () -> JComponent) {
        body.add(inspectorSection(title, expanded, create))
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
            if (node.description?.kind == "Buffer") views.display(message("graph.buffer"))
            return
        }
        if (node is FrameNode.Pass) node.event.shaders.asReversed().firstNotNullOfOrNull(::entry)?.let(::open)
    }

    internal fun descriptor(jump: SourceJump): OpenFileDescriptor? {
        if (project.isDisposed || project.service<RuntimeIndex>().snapshot.fragments[capture] !== fragment) return null
        val file = fragment.files[jump.path]?.file?.takeIf { it.isValid } ?: return null
        return OpenFileDescriptor(project, file, jump.offset)
    }

    fun open(jump: SourceJump) {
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
                for ((eventId, _, accesses) in events) {
                    if (eventId < version.event) continue
                    if (eventId > last) break
                    val local = byEvent[eventId].orEmpty().groupBy { it.access }
                    for (access in accesses) {
                        if (access.resource != version.resource) continue
                        if (access !in local && access.mode != AccessMode.BARRIER) continue
                        add(accessRow(eventId, access, local[access].orEmpty()))
                    }
                }
            }
        }
    }

    private fun accessRow(event: Long, access: ResourceAccess, edges: List<FrameEdge>): InspectorRow {
        val site = fragment.declarations[access]
        val jump = site?.let { SourceJump(it.path, it.fact.offset, "#$event  ${it.fact.name}  ·  ${it.path}") }
        val title = listOfNotNull(site?.fact?.name, access.mode.name, access.evidence).joinToString(" · ")
        val level = edges.map { it.confidence }.distinct().singleOrNull()
        return InspectorRow("#$event  ·  ${access.details()}  ·  ${confidenceLabel(level)}", jump, event, title)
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
