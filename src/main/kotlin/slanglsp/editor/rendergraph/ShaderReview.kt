package slanglsp.editor.rendergraph

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.project.Project
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.FindingKind
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.entryName
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.frameGraph
import slanglsp.gpu.runtime.invalidOffset
import slanglsp.gpu.runtime.mismatch
import slanglsp.language.SlangFileType
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess

internal data class ReviewNote(
    val event: Long,
    val description: String,
    val access: ResourceAccess? = null,
    val shader: String? = null,
    val version: NodeId.Version? = null,
    val related: NodeId? = null,
    val category: ReviewCategory = ReviewCategory.STRUCTURE,
    val caption: String = description,
    val accesses: Set<ResourceAccess> = setOfNotNull(access),
    val pixel: Pair<Int, Int>? = null,
    val field: String? = null,
    val rewrite: Boolean = false,
) {
    val target = version ?: NodeId.Operation(event)
}

internal fun repeatedInputs(event: FrameEvent, textures: Set<String>): List<ReviewNote> {
    val reads = event.accesses.filter {
        it.mode == AccessMode.READ && it.shader.isNotBlank() && it.resource in textures &&
            it.region.mips > 0 && it.region.layers > 0 && it.bindingLabel().isNotBlank()
    }
    return reads.groupBy {
        it.copy(slot = -1, space = -1, groupIndex = -1, portIndex = -1, address = "", element = 0, store = "")
    }.values.mapNotNull { group ->
        val indexed = group.any { it.element != 0L }
        val slots = group.map { it.bindingLabel() + if (indexed) "[${it.element}]" else "" }.distinct()
        if (slots.size < 2) return@mapNotNull null
        val first = group.first()
        val bindings = slots.take(4).joinToString() + if (slots.size > 4) " (+${slots.size - 4})" else ""
        val caption = message("graph.sameView", bindings)
        ReviewNote(event.id, "$caption · ${message("graph.slice", first.region.mip, first.region.layer)}",
            first, category = ReviewCategory.USAGE, caption = caption, accesses = group.toSet())
    }
}

/** Compare recorded state only. Draw arguments, rectangles and dynamic state may still differ. */
internal fun passObservations(events: List<FrameEvent>, inventory: Map<String, GpuResource>): List<ReviewNote> {
    val result = mutableListOf<ReviewNote>()
    val copies = hashMapOf<String, Pair<Long, ResourceAccess>>()
    val seen = hashMapOf<FrameEvent, Long>()
    fun extent(access: ResourceAccess): String? {
        val data = inventory[access.resource] ?: return null
        if (data.kind != "Texture" || data.width <= 0 || data.height <= 0 ||
            access.region.mip !in 0..31 || access.region.mips != 1L
        ) return null
        val mip = access.region.mip.toInt()
        return "${maxOf(1L, data.width shr mip)} × ${maxOf(1L, data.height shr mip)}"
    }
    val shared = inventory.values.flatMap { it.allocations }.groupingBy { it }.eachCount()
    for (event in events) {
        val src = event.accesses.singleOrNull { it.mode == AccessMode.SOURCE }
        val dst = event.accesses.singleOrNull { it.mode == AccessMode.DESTINATION }
        val copy = src != null && dst != null && src.resource != dst.resource && "Resolve" !in event.flags &&
            src.evidence != "ResolveSrc" && dst.evidence != "ResolveDst" && !src.partial && !dst.partial &&
            event.accesses.none {
                (it.resource == src.resource || it.resource == dst.resource) &&
                    it !== src && it !== dst && it.mode != AccessMode.BARRIER
            }
        if (copy) {
            val prior = copies[src.resource]
            if (prior != null && prior.second.region == src.region && src.region.layers > 0 && src.region.mips > 0 &&
                inventory[src.resource]?.let { data ->
                    data.kind == "Texture" && data.allocations.none { shared.getValue(it) > 1 }
                } == true
            ) {
                result.add(ReviewNote(event.id, message("graph.copyChain", prior.first.toString(), event.id.toString()),
                    src, related = NodeId.Operation(prior.first)))
            }
        }
        for ((resource, mode) in event.accesses) {
            if (mode !in setOf(AccessMode.READ, AccessMode.SOURCE, AccessMode.BARRIER)) copies.remove(resource)
        }
        if (copy) copies[dst.resource] = event.id to dst
        if (event.shaders.isEmpty()) continue
        val reads = event.accesses.filter { it.mode == AccessMode.READ }.mapNotNull(::extent).distinct()
        val writes = event.accesses.filter { it.mode == AccessMode.WRITE }.mapNotNull(::extent).distinct()
        if (reads.size == 1 && writes.size == 1 && reads != writes) {
            result.add(ReviewNote(event.id, message("graph.resolutionChange", reads.first(), writes.first())))
        }
        if (event.pipeline.isBlank() || reads.isEmpty() || writes.isEmpty()) continue
        val previous = seen.put(event.copy(id = 0, marker = ""), event.id) ?: continue
        result.add(ReviewNote(event.id, message("graph.repeatedPass", previous.toString()),
            related = NodeId.Operation(previous), category = ReviewCategory.REDUNDANCY))
    }
    return result
}

internal class ShaderReviewModel(fragment: RuntimeFragment, graph: FrameGraph = frameGraph(fragment.versions)) {
    private val frame = fragment.frame
    val sources = frame.shaders.mapValues { (key, shader) ->
        val match = fragment.versions.matches.getValue(key)
        val path = match.comparisonPath ?: match.source
        val debug = shader.sources.getOrNull(shader.sourceIndex) ?: shader.sources.singleOrNull()
        val captured = debug?.text?.takeIf { it.isNotBlank() }
        val current = fragment.reviewSources[path]
        val verified = path != null && fragment.entries[key]?.path == path
        val label = listOfNotNull(stageName(shader.stage), shader.entryName,
            debug?.path?.replace('\\', '/')?.substringAfterLast('/')).joinToString(" · ")
        Source(label, if (verified) current else captured, verified, captured, match.comparisonPath, current)
    }

    class Source(
        val label: String,
        val text: String?,
        val verified: Boolean,
        val captured: String?,
        val path: String?,
        val current: String?,
    ) {
        val changed = captured != null && path != null && current != null && captured != current

        override fun toString() = label

        fun comparison(project: Project): SimpleDiffRequest {
            check(changed)
            val factory = DiffContentFactory.getInstance()
            return SimpleDiffRequest(label,
                factory.create(project, checkNotNull(captured), SlangFileType),
                factory.create(project, checkNotNull(current), SlangFileType),
                message("graph.capturedSource"), path)
        }
    }

    private val observations = buildList {
        val textures = frame.resources.filter { it.kind == "Texture" }.mapTo(hashSetOf()) { it.id }
        if (!fragment.versions.capture.degraded) addAll(passObservations(frame.events, fragment.byResource))
        for (event in frame.events) {
            addAll(repeatedInputs(event, textures))
            for (key in event.shaders) {
                val source = sources[key] ?: continue
                if (source.changed) add(ReviewNote(event.id, message("graph.changedShader", source.label),
                    shader = key, category = ReviewCategory.SHADER))
            }
            for (access in event.accesses) {
                if (access.evidence == "Clear" && access.partial && access.area != null) {
                    add(ReviewNote(event.id, message("graph.partialClear", access.transferRange().orEmpty()), access))
                }
                val shader = frame.shaders[access.shader] ?: continue
                val binding = shader.binding(access)
                val mismatch = mismatch(shader, access, fragment.byResource[access.resource], binding) ?: continue
                val label = access.bindingLabel().ifBlank { access.resource }
                val field = if (mismatch == FindingKind.LAYOUT) binding?.invalidOffset() else null
                val detail = listOfNotNull(message("gpu.${mismatch.name.lowercase()}"), label,
                    field?.let { "${it.key} +${it.value}" }).joinToString(" · ")
                val operation = NodeId.Operation(event.id)
                val version = if (mismatch == FindingKind.LAYOUT) {
                    (graph.outgoing[operation].orEmpty() + graph.incoming[operation].orEmpty()).firstOrNull {
                        it.access == access && graph.bindingEdge(it.version) == it
                    }?.version
                } else null
                add(ReviewNote(event.id, detail, access, version = version,
                    category = ReviewCategory.CORRECTNESS, field = field?.key))
            }
        }
        for ((eventId, access, nextWrite) in fragment.outputs) {
            val label = fragment.declarations[access]?.fact?.name ?: access.bindingLabel().ifBlank { access.resource }
            val reason = nextWrite?.let { message("graph.rewritten", it.toString()) } ?: message("gpu.unconsumed")
            fun output(event: Long) = graph.outgoing[NodeId.Operation(event)].orEmpty().singleOrNull {
                it.access.resource == access.resource && it.access.region == access.region
            }?.version
            val rewritten = nextWrite != null
            add(ReviewNote(eventId, "$label · $reason", access, version = output(eventId),
                related = nextWrite?.let { output(it) ?: NodeId.Operation(it) }, rewrite = rewritten,
                caption = nextWrite?.let { message("graph.rewriteCaption", it.toString()) } ?: reason,
                category = if (rewritten) ReviewCategory.REDUNDANCY else ReviewCategory.USAGE))
        }
    }

    private val order = compareBy<ReviewNote> { it.event }.thenBy { it.category }
    var notes = observations.distinct().sortedWith(order)
        private set
    var byNode = notes.groupBy { it.target }
        private set

    fun updateMatches(matches: List<ReviewNote>) {
        notes = (observations + matches).distinct().sortedWith(order)
        byNode = notes.groupBy { it.target }
    }
}
