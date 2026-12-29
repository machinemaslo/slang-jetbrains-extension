package slanglsp.mcp

import com.google.gson.Gson
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.components.service
import java.util.PriorityQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.RuntimeConnection
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.previewable
import slanglsp.gpu.runtime.sampleBefore
import slanglsp.renderdoc.CaptureRegistry

private const val CAPTURE_DIGEST = "Capture instance ID or unique SHA-256 digest returned by slang_gpu_render_graph."
private const val CURSOR = "Continuation cursor from the preceding page of this query. Omit for the first page."

/** Reads the published project snapshot only. Never return embedded source or compiler arguments. */
class GpuToolset : McpToolset {
    override fun isExperimental() = false
    override fun alwaysIncluded() = true

    @McpTool(name = "slang_gpu_producers")
    @McpDescription("Recorded writes reaching a read. Check current before relying on a source mapping.")
    suspend fun producers(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the read to trace back to its writers.") event: Long,
        @McpDescription(CURSOR) cursor: String? = null,
    ) = query(capture) { edges(event, true, cursor) }

    @McpTool(name = "slang_gpu_consumers")
    @McpDescription("Cached GPU reads reached by a writer event. Includes confidence and copy events.")
    suspend fun consumers(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the write to trace forward to its readers.") event: Long,
        @McpDescription(CURSOR) cursor: String? = null,
    ) = query(capture) { edges(event, false, cursor) }

    @McpTool(name = "slang_gpu_resource_info")
    @McpDescription("Resource format, size, observed lifetime and access history by capture digest and resource ID.")
    suspend fun resourceInfo(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("Resource ID from an event in this capture, such as ResourceId::93.") resource: String,
        @McpDescription(CURSOR) cursor: String? = null,
    ) = query(capture) { info(resource, cursor) }

    @McpTool(name = "slang_gpu_render_graph")
    @McpDescription("List Slang GPU captures, or page through cached events by digest after an event ID.")
    suspend fun renderGraph(
        @McpDescription("Capture instance or unique SHA-256 digest. Omit to list indexed captures.") capture: String? = null,
        @McpDescription("Exclusive event ID cursor. Defaults to -1 for the first page.") after: Long = -1,
    ): String {
        val project = currentCoroutineContext().project
        if (capture == null) {
            val fragments = project.service<RuntimeIndex>().snapshot.fragments
            return Gson().toJson(fragments.map { (path, f) ->
                mapOf("capture" to f.digest, "instance" to f.instance, "name" to path.substringAfterLast('/').substringAfterLast('\\'),
                    "api" to f.versions.capture.header.api, "events" to f.frame.events.size)
            })
        }
        return query(capture) { events(after) }
    }

    @McpTool(name = "slang_gpu_pipeline")
    @McpDescription("Show the recorded pipeline, stages, entry points and shader matches at a capture event.")
    suspend fun pipeline(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the draw or dispatch to inspect.") event: Long,
    ) = query(capture) { pipelineAt(event) }

    @McpTool(name = "slang_gpu_layout")
    @McpDescription("Return reflected member offsets, strides and observed ranges for a captured buffer ID.")
    suspend fun layout(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("Buffer resource ID from this capture, such as ResourceId::107.") resource: String,
        @McpDescription(CURSOR) cursor: String? = null,
    ) = query(capture) { layouts(resource, cursor) }

    @McpTool(name = "slang_gpu_impact")
    @McpDescription("Transitive dependencies through current mappings only. Reachability does not prove pixel impact.")
    suspend fun impact(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the writer to start tracing downstream dependencies from.") event: Long,
        @McpDescription(CURSOR) cursor: String? = null,
    ) = query(capture) { downstream(event, cursor) }

    private suspend fun query(capture: String, operation: GpuQuery.() -> Any): String {
        val project = currentCoroutineContext().project
        val entries = project.service<RuntimeIndex>().snapshot.fragments
        val fragment = resolveCapture(entries.values, capture)
        val probable = project.service<CaptureRegistry>().state.probable
        return withContext(Dispatchers.Default) {
            val result = GpuQuery(fragment, probable) { ensureActive() }.operation()
            ensureActive()
            if (project.service<RuntimeIndex>().snapshot.fragments.values.none { it === fragment }) {
                throw McpExpectedError("Capture mapping changed. Refresh the list of captures.")
            }
            Gson().toJson(mapOf("capture" to fragment.digest, "instance" to fragment.instance, "result" to result))
        }
    }
}

internal fun resolveCapture(entries: Collection<RuntimeFragment>, capture: String): RuntimeFragment {
    val matches = entries.filter { it.instance == capture || it.digest == capture }
    if (matches.size > 1) throw McpExpectedError("Multiple mappings share this digest. Select a capture instance.")
    return matches.singleOrNull()
        ?: throw McpExpectedError("Capture not indexed. List available instances with slang_gpu_render_graph.")
}

internal class GpuQuery(
    private val fragment: RuntimeFragment, private val probable: Boolean, private val checkActive: () -> Unit = {},
) {
    private val versions = fragment.versions
    private val frame = fragment.frame
    private fun visible(confidence: Confidence) =
        confidence == Confidence.VERIFIED || probable && confidence == Confidence.PROBABLE

    private fun page(rows: Sequence<Any>, query: String = "", cursor: String? = null): Map<String, Any> {
        val prefix = "${fragment.instance}:$probable:$query:"
        val start = if (cursor == null) 0 else cursor.takeIf { it.startsWith(prefix) }
            ?.substring(prefix.length)?.toIntOrNull()?.takeIf { it in 0..Int.MAX_VALUE - 101 }
            ?: throw McpExpectedError("Cursor is stale or belongs to a different query.")
        val items = rows.drop(start).take(101).toList()
        return buildMap {
            put("items", items.take(100))
            put("truncated", items.size > 100)
            if (items.size > 100 && query.isNotEmpty()) put("cursor", "$prefix${start + 100}")
        }
    }

    fun events(after: Long) = page(fragment.queries.eventsAfter(after).asSequence())

    fun edges(event: Long, producers: Boolean, cursor: String? = null): Map<String, Any> {
        val links = if (producers) fragment.producers[event] else fragment.consumers[event]
        val result = page(links.orEmpty().asSequence().filter {
            checkActive()
            visible(it.confidence)
        }.map {
            mapOf(
                "writer" to it.version.writer?.event, "reader" to it.consumer.event, "copies" to it.version.copies,
                "writerOrdinal" to it.version.writer?.ordinal, "readerOrdinal" to it.consumer.ordinal,
                "readerRegion" to it.access.region, "readerBefore" to it.access.sampleBefore(true),
                "resource" to it.version.resource, "generation" to it.version.generation, "region" to it.version.region,
                "current" to it.current, "confidence" to it.confidence,
            )
        }, "edges:$event:$producers", cursor)
        if (!producers) return result
        val limited = versions.history.limitedReads(event)
        return result + ("limitedReadOrdinals" to limited)
    }

    fun info(resource: String, cursor: String? = null): Map<String, Any?> {
        val history = fragment.queries.history(resource)
        return mapOf("resource" to fragment.byResource[resource], "first" to history.firstOrNull()?.id,
            "last" to history.lastOrNull()?.id,
            "events" to page(history.asSequence().map {
                checkActive()
                it.id
            }, "history:$resource", cursor))
    }

    fun pipelineAt(event: Long): Map<String, Any?> {
        val pass = fragment.byEvent[event] ?: return emptyMap()
        return mapOf("pass" to pass, "replaySupport" to versions.capture.header.support,
            "shaderDebugging" to frame.shaderDebugging, "limitedReadOrdinals" to versions.history.limitedReads(event),
            "shaders" to pass.shaders.map { key ->
            val module = frame.shaders[key]
            val match = versions.matches[key]
            mapOf("stage" to module?.stage, "entry" to module?.entry, "binary" to module?.binary,
                "debuggable" to module?.debuggable, "debugStatus" to module?.debugStatus,
                "sourceDebugInfo" to !module?.sources.isNullOrEmpty(),
                "verifiedPreviewRecipe" to (match?.verified?.build?.previewable == true),
                "confidence" to match?.confidence, "current" to match?.current, "navigable" to (match?.verified != null),
                "source" to match?.source?.substringAfterLast('/'))
        })
    }

    fun layouts(resource: String, cursor: String? = null) = page(fragment.queries.history(resource).asSequence().flatMap { event ->
        checkActive()
        event.accesses.asSequence().mapIndexedNotNull { ordinal, access ->
            if (access.resource != resource) return@mapIndexedNotNull null
            val shader = frame.shaders[access.shader] ?: return@mapIndexedNotNull null
            val binding = shader.binding(access)?.takeIf { it.offsets.isNotEmpty() } ?: return@mapIndexedNotNull null
            mapOf("event" to event.id, "ordinal" to ordinal, "entry" to shader.entry, "binding" to binding, "range" to access.region,
                "descriptorStride" to access.stride, "current" to versions.matches[access.shader]?.current)
        }
    }, "layout:$resource", cursor)

    /** Merge reachable writer slices in event order. All incoming paths precede a reader's outgoing edges. */
    fun downstream(event: Long, cursor: String? = null) = page(sequence {
        class Path(val edges: Iterator<RuntimeConnection>, val from: Confidence) {
            var next = 0L
            var confidence = Confidence.UNKNOWN

            fun advance(): Boolean {
                for (edge in edges) {
                    checkActive()
                    if (!edge.current || !visible(edge.confidence)) continue
                    next = edge.consumer.event
                    confidence = minOf(from, edge.confidence)
                    return true
                }
                return false
            }
        }
        val pending = PriorityQueue<Path>(compareBy { it.next })
        fun visit(id: Long, confidence: Confidence) {
            val edges = fragment.consumers[id] ?: return
            val path = Path(edges.iterator(), confidence)
            if (path.advance()) pending.add(path)
        }
        visit(event, Confidence.VERIFIED)
        while (pending.isNotEmpty()) {
            val id = pending.element().next
            var confidence = Confidence.UNKNOWN
            while (pending.peek()?.next == id) {
                val path = pending.remove()
                confidence = maxOf(confidence, path.confidence)
                if (path.advance()) pending.add(path)
            }
            yield(mapOf("event" to id, "confidence" to confidence))
            visit(id, confidence)
        }
    }, "impact:$event", cursor)
}
