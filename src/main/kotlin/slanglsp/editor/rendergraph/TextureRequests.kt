package slanglsp.editor.rendergraph

import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.ReplayData
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ReplayRow
import slanglsp.renderdoc.Texels

internal data class TextureDisplay(val query: ReplayQuery, val mapping: Mapping, val histogram: Boolean)

internal class TextureFrame(val display: TextureDisplay, val data: ReplayData, val rendered: RenderedTile) {
    val query get() = display.query

    fun summary(width: Int, height: Int, undefined: Boolean): String {
        val spec = checkNotNull(data.tile).spec
        val scope = if (query.step == 1 && spec.width == width && spec.height == height) message("graph.full")
        else message("graph.sampled", query.x, query.y, query.step)
        val stats = rendered.statistics
        return listOfNotNull(
            when {
                data.prior != null -> message("graph.compare", checkNotNull(query.image).event.toString())
                undefined -> message("graph.undefined")
                else -> null
            },
            scope,
            if (display.histogram || display.mapping.markInvalid) stats.summary(query, spec.width) else null,
            if (data.prior != null && stats.changed == 0) message("graph.unchanged") else null,
        ).joinToString(" · ")
    }

    fun sample(request: ImageRequest, x: Int, y: Int): String? {
        if (query.step != 1) return null
        val tile = when {
            query.image == request -> checkNotNull(data.tile)
            request.before && query.image == request.copy(before = false) -> data.prior ?: return null
            else -> return null
        }
        val u = x - query.x
        val v = y - query.y
        if (u !in 0 until tile.spec.width || v !in 0 until tile.spec.height) return null
        return tile.describe(v * tile.spec.width + u)
    }

    private fun Texels.describe(index: Int) = spec.component + "  " + (0 until spec.channels).joinToString {
        value(index, it).toString()
    }
}

/** One editor session, confined to its EDT scope. Keep only the last displayed tile and its raw samples. */
internal class TextureRequests(
    private val scope: CoroutineScope,
    private val query: suspend (ReplayQuery) -> ReplayData,
) {
    private var frame: TextureFrame? = null
    private var pending: TextureDisplay? = null
    private var rendering: Job? = null
    private var picking: Job? = null
    private var history: Job? = null
    val started get() = rendering != null || frame != null
    val loadingHistory get() = history?.isActive == true

    fun cancelRender() {
        rendering?.cancel()
    }

    fun cancelPick() {
        picking?.cancel()
    }

    fun cancelHistory() {
        history?.cancel()
    }

    fun cancel() {
        cancelRender()
        cancelPick()
        cancelHistory()
    }

    fun reset() {
        cancel()
        rendering = null
        pending = null
        frame = null
    }

    fun render(
        display: TextureDisplay,
        status: (String) -> Unit,
        publish: (TextureFrame) -> Unit,
    ) {
        if (display == pending && rendering?.isActive == true) return
        cancelRender()
        val loaded = frame
        if (loaded?.display == display) {
            publish(loaded)
            return
        }
        pending = display
        rendering = scope.launch {
            try {
                delay(85.milliseconds)
                status(message("graph.working"))
                val request = display.query
                val response = loaded?.takeIf { it.query == request }?.data ?: query(request)
                ensureActive()
                val active = if (request.compare && response.prior == null) {
                    display.copy(query = request.copy(compare = false), mapping = display.mapping.copy(mode = CompareMode.CURRENT))
                } else display
                val rendered = withContext(Dispatchers.Default) {
                    renderTile(checkNotNull(response.tile), response.prior, active.mapping, active.histogram)
                }
                ensureActive()
                val result = TextureFrame(active, response, rendered)
                frame = result
                publish(result)
            } catch (error: IOException) {
                ensureActive()
                status(inspectionError(error))
            }
        }
    }

    fun pick(request: ImageRequest, target: Pair<Int, Int>, publish: (String) -> Unit) {
        cancelPick()
        val (x, y) = target
        val prefix = "($x, $y)  "
        val local = frame?.sample(request, x, y)
        publish(prefix + local.orEmpty())
        if (local != null) return
        picking = scope.launch {
            delay(220.milliseconds)
            val text = try {
                frame?.sample(request, x, y) ?: query(ReplayQuery(QueryKind.PICK, request, x = x, y = y))
                    .rows.firstOrNull()?.cells.orEmpty().joinToString("  ")
            } catch (error: IOException) {
                inspectionError(error)
            }
            ensureActive()
            publish(prefix + text)
        }
    }

    fun history(
        request: ImageRequest, x: Int, y: Int, failed: (String) -> Unit, publish: (List<ReplayRow>) -> Unit,
    ) {
        cancelHistory()
        cancelPick()
        history = scope.launch {
            try {
                val rows = query(ReplayQuery(QueryKind.HISTORY, request, x = x, y = y)).rows
                ensureActive()
                publish(rows)
            } catch (error: IOException) {
                ensureActive()
                failed(inspectionError(error))
            }
        }
    }
}
