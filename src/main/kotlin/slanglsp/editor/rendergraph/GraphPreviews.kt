package slanglsp.editor.rendergraph

import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import slanglsp.gpu.graph.NodeId
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.IMAGE_BATCH
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.Preview
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.TexturePreviews

/** Process a stable viewport once, even when it contains more entries than the sample cache. */
internal class BufferSamples {
    private val unsupported = hashSetOf<NodeId.Version>()

    suspend fun load(
        visible: List<BufferPreview>,
        query: suspend (ReplayQuery) -> ByteArray,
        publish: (BufferPreview, ByteArray) -> Unit,
    ) {
        for ((index, preview) in visible.withIndex()) {
            if (index > 0 && index % 8 == 0) yield()
            val id = preview.link.version
            if (id in unsupported) continue
            val request = preview.request ?: continue
            try {
                val bytes = query(request)
                currentCoroutineContext().ensureActive()
                publish(preview, bytes)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (error !is RenderDocException || error.reason != Failure.UNSUPPORTED) return
                unsupported.add(id)
            }
        }
    }
}

/** Runs in the editor's EDT scope. Only immutable requests and completed images cross the IO boundary. */
internal class GraphPreviews(
    private val source: TexturePreviews,
    private val path: String,
    private val scene: GraphScene,
    private val canvas: GraphCanvas,
    private val panel: ImagePanel,
) {
    private val viewport = MutableStateFlow(0L)
    private val selection = MutableStateFlow(0L)
    private val samples = BufferSamples()

    private suspend fun displaySelection() = coroutineScope {
        val request = panel.request?.takeIf { panel.isShowing } ?: return@coroutineScope
        val small = request.copy(large = false)
        val visible = canvas.previews.entries.firstOrNull { scene.inspections.cards[it.key]?.request == small }
        visible?.let { panel.display(it.value, thumbnail = true) }
        val indicator = launch {
            delay(1.seconds)
            panel.loading()
        }
        try {
            val result = load(listOf(request), 35.milliseconds).getValue(request)
            ensureActive()
            if (panel.request != request || !panel.isShowing) return@coroutineScope
            panel.display(result)
            if (result.image != null && visible?.value?.failure != null) {
                canvas.previews.remove(visible.key)
                viewport.value++
            }
        } finally {
            indicator.cancel()
        }
    }

    suspend fun observe() = coroutineScope {
        canvas.viewportChanged = { viewport.value++ }
        panel.changed = { selection.value++ }
        launch { selection.collectLatest { displaySelection() } }
        viewport.collectLatest {
            // Coalesce pan events for one frame. Only cold batches need a longer settling period.
            delay(16.milliseconds)
            val visible = canvas.visibleTextures()
            canvas.previews.keys.retainAll(visible.toHashSet())
            val pending = linkedMapOf<ImageRequest, MutableList<NodeId.Version>>()
            for (id in visible) {
                if (id in canvas.previews) continue
                val selection = scene.inspections.cards.getValue(id)
                if (selection.issue != null) {
                    canvas.showPreview(id, Preview(failure = Failure.UNSUPPORTED))
                } else {
                    pending.getOrPut(selection.request) { mutableListOf() }.add(id)
                }
            }
            for ((index, batch) in pending.keys.chunked(IMAGE_BATCH).withIndex()) {
                val results = load(batch, if (index == 0) 124.milliseconds else Duration.ZERO)
                currentCoroutineContext().ensureActive()
                if (!canvas.isShowing || !canvas.thumbnails) break
                for ((request, preview) in results) {
                    for (id in pending.getValue(request)) canvas.showPreview(id, preview)
                    if (panel.isShowing && panel.request == request.copy(large = true)) {
                        panel.display(preview, thumbnail = true)
                    }
                }
            }
            // Let image previews finish first. Inspector samples may arrive during the settling delay.
            if (canvas.visibleBuffers().isNotEmpty()) {
                delay(350.milliseconds)
                samples.load(canvas.visibleBuffers(), { request ->
                    checkNotNull(source.inspect(path, scene.graph.digest, request).page).bytes
                }) { preview, bytes -> canvas.showBuffer(preview.link, bytes) }
            }
        }
    }

    private suspend fun load(requests: List<ImageRequest>, settleDelay: Duration): Map<ImageRequest, Preview> = try {
        source.load(path, scene.graph.digest, requests, settleDelay)
    } catch (error: IOException) {
        val failure = (error as? RenderDocException)?.reason ?: Failure.OPEN
        requests.associateWith { Preview(failure = failure) }
    }
}
