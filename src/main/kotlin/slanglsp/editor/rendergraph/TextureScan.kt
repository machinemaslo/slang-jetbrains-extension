package slanglsp.editor.rendergraph

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayData
import slanglsp.renderdoc.ReplayQuery

internal data class TextureScan(val completed: Int, val skipped: Int, val findings: List<ReviewNote>)

private data class SliceKey(
    val width: Long,
    val height: Long,
    val format: String,
    val component: String,
    val digest: String,
)

/** Issue replay requests serially. Only a complete slice fingerprint establishes equality. */
internal suspend fun scanTextures(
    targets: Map<NodeId.Version, Inspection>,
    names: Map<NodeId, String>,
    query: suspend (ReplayQuery) -> ReplayData,
    progress: (Int, Int) -> Unit,
): TextureScan {
    val outputs = mutableMapOf<SliceKey, NodeId.Version>()
    val findings = mutableListOf<ReviewNote>()
    var completed = 0

    fun duplicate(from: NodeId.Version, to: NodeId.Version) {
        val caption = message("graph.equalSlice", to.event.toString(), names.getValue(to))
        val first = targets.getValue(from).slice()
        val second = targets.getValue(to).slice()
        val detail = "$caption · $first" + if (first != second) " ↔ $second" else ""
        findings.add(ReviewNote(from.event, detail, version = from, related = to,
            category = ReviewCategory.REDUNDANCY, caption = caption))
    }

    for ((index, entry) in targets.entries.withIndex()) {
        currentCoroutineContext().ensureActive()
        progress(index + 1, targets.size)
        val (id, selection) = entry
        if (selection.issue != null) continue
        val image = selection.request
        val step = ((maxOf(selection.width, selection.height) - 1) / 512 + 1).toInt()
        val request = ReplayQuery(QueryKind.TEXELS, image, step = step, compare = selection.comparable,
            fingerprint = !image.before && selection.resource.format.isNotBlank())
        val data = try {
            query(request)
        } catch (error: RenderDocException) {
            if (error.reason == Failure.UNSUPPORTED) continue
            throw error
        }
        val digest = data.sliceDigest
        if (request.fingerprint && digest != null) {
            val key = SliceKey(selection.width, selection.height, selection.resource.format, image.component, digest)
            val match = outputs.putIfAbsent(key, id)
            if (match != null) {
                duplicate(id, match)
                duplicate(match, id)
            }
        }
        val note = withContext(Dispatchers.Default) { selection.observation(id, request, data) }
        if (note != null) findings.add(note)
        completed++
    }
    return TextureScan(completed, targets.size - completed, findings)
}

private fun Inspection.slice() =
    "${message("graph.slice", request.mip, request.layer)} · ${message("graph.sample")} ${request.sample}"

private suspend fun Inspection.observation(id: NodeId.Version, query: ReplayQuery, data: ReplayData): ReviewNote? {
    val tile = checkNotNull(data.tile)
    val spec = tile.spec
    val stats = textureStatistics(tile, data.prior)
    val (text, category) = when {
        stats.invalid > 0 -> stats.summary(query, spec.width) to ReviewCategory.CORRECTNESS
        data.prior != null && stats.changed == 0 -> message("graph.unchanged") to ReviewCategory.REDUNDANCY
        stats.constant -> message("graph.constant") to ReviewCategory.STRUCTURE
        else -> return null
    }
    val scope = if (query.step == 1 && spec.width.toLong() == width && spec.height.toLong() == height) {
        message("graph.full")
    } else message("graph.sampled", 0, 0, query.step)
    val caption = "$text · $scope"
    return ReviewNote(request.event, "$caption · ${slice()}", version = id, category = category, caption = caption,
        pixel = stats.invalidPixel(query, spec.width))
}
