package slanglsp.editor.rendergraph

import java.awt.geom.RoundRectangle2D
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.Box
import slanglsp.gpu.graph.CARD_HEADER
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.STAGE_STEP
import slanglsp.gpu.graph.fieldCenter
import slanglsp.gpu.graph.passHeaderHeight

internal data class Port(val link: FrameEdge, val y: Int, val name: String, val code: CodeLine? = null) {
    val type = code?.type?.text.orEmpty()
    val semantic = link.access.takeIf { it.evidence == "ColorTarget" }?.bindingLabel().orEmpty()
}

internal class Card(
    val node: FrameNode,
    val box: Box,
    graph: FrameGraph,
    labels: GraphLabels,
    val inputs: List<Port>,
    val outputs: List<Port>,
) {
    private val pass = node as? FrameNode.Pass
    val shaderPass = pass != null && pass.stageRows > 0
    val symbol = node.symbol()
    val headerHeight = pass?.let(::passHeaderHeight) ?: CARD_HEADER
    val kind = pass?.kind
    val resource = node as? FrameNode.Resource
    val binding = resource?.let { labels.bindingCard(it) }
    val previous = resource?.let { graph.previous[it.id] }
    val next = resource?.let { graph.next[it.id] }
    val historyHeight = if (previous != null || next != null) 24 else 0
    private val writer = resource?.let { graph.incoming[it.id]?.singleOrNull() }
    val area = writer?.access?.takeIf { it.partial }?.area
    val writtenBy = writer?.operation
    private val shape = box.roundedBox(if (pass == null) 20.0 else 24.0)

    private fun Box.roundedBox(arc: Double) =
        RoundRectangle2D.Double(x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble(), arc, arc)

    fun shapeAt(bounds: Box, zoom: Double): RoundRectangle2D.Double {
        if (bounds === box) return shape
        val arc = minOf(shape.arcWidth * 0.6 / zoom, bounds.height / 3.0, bounds.width / 3.0)
        return bounds.roundedBox(arc)
    }

    val title = labels.names.getValue(node.id)
    private val stages = pass?.shaders.orEmpty().map { stageName(it.stage) to it.fileName }
    val visibleStages = if (stages.size > 3) stages.take(2) else stages
    val samplers = pass?.samplers.orEmpty().map { it.sampler }
    private val signatures = pass?.shaders.orEmpty().take(visibleStages.size).map { labels.code.entry(it.key) }
    val ports = (inputs + outputs).sortedBy { it.y }
    val bindingRows = buildMap {
        for ((link, y) in ports) put(link, y)
        for (group in pass?.groups?.values.orEmpty()) {
            for (link in group.links) put(link, box.y + group.anchor(link.access.port))
        }
    }

    fun portAt(y: Double): Port? {
        if (!shaderPass) return null
        return ports.firstOrNull { kotlin.math.abs(it.y - y) <= 12 }
    }

    private fun stageIndex(y: Double): Int? {
        if (pass == null) return null
        val top = box.y + pass.stageCenter(0) - STAGE_STEP / 2
        if (y < top) return null
        return ((y - top) / STAGE_STEP).toInt().takeIf { it in signatures.indices }
    }

    fun stageAt(y: Double) = stageIndex(y)?.let(signatures::get)

    /** Keep finding hit targets on the same row as the declarations, including projected descriptor sets. */
    fun findingRows(note: ReviewNote): List<Pair<Int, Int>> = buildList {
        if (note.rewrite && next == note.related && next != null) {
            add(box.x + box.width / 3 to box.bottom - 12)
        }
        if (note.field != null && binding != null && resource != null) {
            val index = binding.layout.indexOfFirst { it.text == note.field }
            if (index >= 0) add(box.right - 12 to box.y + resource.fieldCenter(index))
        }
        if (pass == null) return@buildList
        if (note.shader != null) {
            val stage = pass.shaders.indexOfFirst { it.key == note.shader }
            if (stage >= 0 && pass.stageRows > 0) {
                add(box.right - 14 to box.y + pass.stageCenter(minOf(stage, pass.stageRows - 1)))
            }
        }
        for ((link, y) in ports) {
            if (link.access !in note.accesses) continue
            val x = if (link.from == pass.id) box.x + 14 else box.right - 14
            add(x to y)
        }
        for (access in note.accesses) {
            val group = pass.groups[access.group] ?: continue
            if (access.port in group.slotNumbers) add(box.right - 14 to box.y + group.anchor(access.port))
        }
    }.distinct()

    fun historyAt(x: Double, y: Double): NodeId.Version? {
        if (historyHeight == 0 || y !in (box.bottom - historyHeight).toDouble()..box.bottom.toDouble()) return null
        return when {
            x < box.x + box.width / 3 -> previous
            x > box.right - box.width / 3 -> next
            else -> null
        }
    }

    val typeCenter = box.y + CARD_HEADER + 10
    fun bindingAt(y: Double) = binding?.type?.takeIf { kotlin.math.abs(y - typeCenter) <= 10 }

    private val type = when {
        binding != null -> binding.type.text
        resource?.external == true -> message("graph.external")
        else -> resource?.type().orEmpty()
    }
    private val data = resource?.description
    private val slice = resource?.id?.region?.takeIf { data != null && data.width > 0 && (it.mip > 0 || it.layer > 0) }
    val versionLabel = resource?.takeIf { !it.external && it.push == null }?.let {
        val producer = writtenBy?.let(graph.nodes::get) as? FrameNode.Pass
        val origin = producer?.kind?.takeIf { producer.transfer }?.let { kind -> message("graph.$kind") }
        listOfNotNull(origin, "v${it.id.generation}", "#${it.id.event}").joinToString(" · ")
    }
    val targetLines = pass?.let(labels::transferLines).orEmpty()
    val dimensions = when {
        data == null -> ""
        binding != null -> binding.size
        slice != null -> {
            val mip = slice.mip.toInt()
            "${maxOf(1L, data.width shr mip)} × ${maxOf(1L, data.height shr mip)}"
        }
        data.width > 0 -> "${data.width} × ${data.height}"
        else -> ""
    }
    val format = data?.compactFormat().orEmpty()
    private val summary = listOf(dimensions, format)
        .filter { it.isNotBlank() }.joinToString("   ")
    val imageRows = listOfNotNull(
        dimensions.takeIf { it.isNotBlank() }, format.takeIf { it.isNotBlank() },
        if (resource?.external == true) message("graph.external") else null,
    )
    val sliceLabel = slice?.let { message("graph.slice", it.mip, it.layer) }
    val operation = kind?.let { message("graph.$it") }?.takeUnless {
        it == title || pass?.transfer == true && pass.event.marker.isBlank()
    }
    val subtitle = when {
        pass != null -> listOfNotNull(operation, "#${pass.event.id}").joinToString("  ·  ")
        binding != null -> binding.size
        else -> dimensions.ifEmpty { type }
    }
    val event = pass?.let { "#${it.event.id}" }
    val compactEvent = event ?: writtenBy?.let { "#${it.event}" }
    val tooltip = buildList {
        addAll(listOfNotNull(title, subtitle, type, summary, sliceLabel, versionLabel ?: binding?.version,
            binding?.location, binding?.more))
        addAll(targetLines)
        addAll(samplers)
        binding?.values?.mapTo(this) { it.text }
    }.filter { it.isNotBlank() }.distinct().joinToString(" · ")
    val extra = if (stages.size > 3) message("graph.moreStages", stages.size - 2) else ""
    private val stageInputs = pass?.shaders.orEmpty().asReversed()
        .flatMap { it.inputs }.map { it.inputName() }.distinct()
    private val stageLine = if (stageInputs.isEmpty()) "" else
        "${message("graph.inputs")}: ${stageInputs.joinToString(", ")}"
    private val resourceLine = inputs.joinToString(", ") { it.name }
    private val values = resource?.push?.fields?.map { "${it.name} = ${it.value}" }
        ?: binding?.values.orEmpty().map { it.text }

    class BindingRow(
        val address: String,
        val label: String,
        val type: String,
        val status: String,
        val accessed: Boolean,
        val declaration: CodeLine?,
        val fields: List<String> = emptyList(),
    ) {
        val name = "$address $label"
    }

    class Section(val group: DescriptorGroup, labels: GraphLabels) {
        val caption = group.label(short = true)
        val count = message("graph.setSummary", group.slots.size, group.accessed)
        val rows = group.inline.map { slot ->
            val block = group.uniforms[slot.slot]?.push
            val links = group.bySlot[slot.slot].orEmpty()
            val link = links.firstOrNull()
            val declaration = link?.let(labels.code::port)
            val type = declaration?.type?.text ?: slot.typeLabel()
            if (block != null) {
                val fields = block.fields.take(3).map { "${it.name} = ${it.value}" }
                return@map BindingRow(
                    "[${slot.slot}]", block.name, type,
                    message("graph.inlineSize", block.size), true, declaration, fields,
                )
            }
            val name = link?.let(labels::port) ?: type
            val access = links.map { it.access.mode.name }.distinct().joinToString(" / ")
            val address = slot.address.ifEmpty { slot.slot.toString() }
            BindingRow("[$address]", name, if (type == name) "" else type,
                access.ifBlank { slot.stateLabel() }, slot.status == "accessed", declaration)
        }
    }

    val sections = pass?.groups?.values.orEmpty().map { Section(it, labels) }

    fun groupAt(y: Double): DescriptorGroup? {
        val local = y - box.y
        return sections.firstOrNull { local >= it.group.top && local < it.group.bottom }?.group
    }

    fun bindingTooltip(group: DescriptorGroup, slot: Int): String {
        val row = sections.first { it.group === group }.rows[group.inline.indexOfFirst { it.slot == slot }]
        return (listOf(row.name, row.declaration?.text ?: row.type, row.status) + row.fields)
            .filter { it.isNotBlank() }.joinToString(" · ")
    }

    // Keep details available to assistive technology even at overview zoom.
    val lines = buildList {
        add(title)
        stages.mapTo(this) { (stage, name) -> "$stage  $name" }
        listOfNotNull(stageLine, resourceLine, type, summary, sliceLabel, versionLabel).filterTo(this) { it.isNotBlank() }
        addAll(targetLines)
        addAll(samplers)
        addAll(values)
        if (binding != null) {
            add(binding.size)
            add(binding.category)
            if (versionLabel == null) add(binding.version)
            if (binding.location.isNotBlank()) add(binding.location)
        }
        previous?.let { add(message("graph.previousVersion", it.event.toString())) }
        next?.let { add(message("graph.nextVersion", it.event.toString())) }
        ports.mapTo(this) {
            it.code?.text ?: listOf(it.name, it.link.access.clearValue).filter(String::isNotBlank).joinToString(" · ")
        }
        for (section in sections) {
            add(section.caption)
            add(section.count)
            for (row in section.rows) {
                add(row.name)
                add(row.type)
                add(row.status)
                addAll(row.fields)
            }
        }
    }
}
