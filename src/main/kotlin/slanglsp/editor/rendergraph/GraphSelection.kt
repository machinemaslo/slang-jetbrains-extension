package slanglsp.editor.rendergraph

import slanglsp.gpu.graph.DescriptorKey
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Preview

internal class GraphContent {
    var thumbnails = true
    val previews = mutableMapOf<NodeId.Version, Preview>()
    val samples = linkedMapOf<NodeId.Version, List<BindingValue>>()
    val dispatches = mutableMapOf<NodeId.Operation, String>()
}

internal class GraphFindings(scene: GraphScene, review: ShaderReviewModel?) {
    private val notes = review?.notes.orEmpty()
    val annotations = notes.groupBy(scene::anchor)
    val rowNotes = annotations.mapValues { (id, items) ->
        val card = scene.cards[id] ?: return@mapValues emptyMap()
        items.flatMap { note -> card.findingRows(note).map { it to note } }.groupBy({ it.first }, { it.second })
    }
    val markedRows = rowNotes.mapValues { (_, rows) -> rows.keys.mapTo(hashSetOf()) { it.second } }
    private val sources = review?.sources.orEmpty()
    val changedStages = rowNotes.mapValues { (_, rows) ->
        buildMap {
            for ((position, items) in rows) {
                val key = items.firstNotNullOfOrNull { it.shader } ?: continue
                val path = sources[key]?.path ?: continue
                put(position.second, path.substringAfterLast('/').substringAfterLast('\\'))
            }
        }
    }

    fun showCaption(id: NodeId, notes: List<ReviewNote>) =
        notes.singleOrNull()?.shader == null || changedStages[id].isNullOrEmpty()
}

/** Selection and hover are independent: leaving a card restores the selected trace. */
internal class GraphSelection {
    var activeGroup: DescriptorKey? = null
    private var activeSlot: Int? = null
    var selected: NodeId? = null
    var edge: FrameEdge? = null
    var highlighted = emptySet<NodeId>()
    var historyEvent: NodeId? = null
    var trace = emptySet<FrameEdge>()
    var direct = emptySet<FrameEdge>()
    private var hoveredLinks = emptyList<FrameEdge>()
    private var hoveredCard: NodeId? = null
    private var hoveredResource: NodeId.Version? = null
    var currentNote: ReviewNote? = null
    var hoverTrace = emptySet<FrameEdge>()
    var hoverNodes = emptySet<NodeId>()

    fun select(
        id: NodeId?, link: FrameEdge? = null, note: ReviewNote? = null,
        group: DescriptorKey? = null, slot: Int? = null,
    ) {
        clearHover()
        selected = id
        edge = link
        currentNote = note
        activeGroup = group
        activeSlot = slot
        historyEvent = null
    }

    fun hovered(id: NodeId) = id == hoveredCard || id == hoveredLinks.singleOrNull()?.version || id == hoveredResource

    fun hover(scene: GraphScene, hit: GraphHit): Boolean {
        val graph = scene.visual
        val resource = hit.resource
        val links = hit.links
        val card = hit.card
        if (hoveredLinks == links && hoveredCard == card?.node?.id && hoveredResource == resource) return false
        hoveredCard = card?.node?.id
        hoveredLinks = links
        hoveredResource = resource
        hoverTrace = when {
            resource != null -> graph.adjacent(resource) + scene.model.preservedAt(resource)
            links.size == 1 -> graph.through(links.single())
            else -> links.toSet()
        }
        hoverNodes = hoverTrace.flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
        return true
    }

    fun clearHover() {
        hoveredLinks = emptyList()
        hoveredResource = null
        hoveredCard = null
        hoverTrace = emptySet()
        hoverNodes = emptySet()
    }

    private fun FrameGraph.highlightIssue(id: NodeId, note: ReviewNote) {
        val matching = if (note.accesses.isEmpty()) emptySet() else {
            (incoming[id].orEmpty() + outgoing[id].orEmpty()).filter {
                it.access in note.accesses
            }.toSet()
        }
        if (matching.isNotEmpty()) {
            trace = matching + matching.flatMap { incoming[it.version].orEmpty() }
            direct = trace
            highlighted = trace.flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
        }
        val related = note.related
        if (related != null) {
            val other = if (related is NodeId.Version) incoming[related].orEmpty() else emptyList()
            trace = trace + other
            direct = direct + other
            highlighted = highlighted + related + other.map { it.from }
        }
    }

    private fun FrameGraph.adjacent(id: NodeId) = buildSet {
        addAll(incoming[id].orEmpty())
        addAll(outgoing[id].orEmpty())
    }

    // For a read, follow the writer and that reader only. A write feeds every reader of its version.
    private fun FrameGraph.through(link: FrameEdge) = buildSet {
        add(link)
        if (link.from is NodeId.Version) addAll(incoming[link.from].orEmpty())
        else addAll(outgoing[link.to].orEmpty())
    }

    fun updateTrace(scene: GraphScene) {
        val graph = scene.visual
        val id = selected
        val link = edge
        trace = if (id == null) emptySet() else graph.trace(id, link)
        val history = if (id == null) emptyList() else scene.model.preservedAt(id)
        if (history.isNotEmpty()) {
            trace = trace + history.flatMap { graph.incoming[it.from].orEmpty() }
        }
        highlighted = buildSet {
            if (id == null) return@buildSet
            add(id)
            for ((from, to) in trace) {
                add(from)
                add(to)
            }
            for ((from, to) in history) {
                add(from)
                add(to)
            }
        }
        val group = activeGroup?.let { (graph.nodes[id] as? FrameNode.Pass)?.groups?.get(it.space) }
        direct = when {
            id == null -> emptySet()
            group != null -> (activeSlot?.let { group.bySlot[it].orEmpty() } ?: group.links).toSet()
            link != null -> graph.through(link)
            else -> graph.adjacent(id) + history
        }
        if (id != null) currentNote?.let { graph.highlightIssue(id, it) }
    }
}
