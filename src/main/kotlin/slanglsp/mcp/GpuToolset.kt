package slanglsp.mcp

import com.google.gson.Gson
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.components.service
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import slanglsp.gpu.Confidence
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.RuntimeIndex
import slanglsp.renderdoc.CaptureRegistry

private const val CAPTURE_DIGEST = "SHA-256 digest of an indexed capture returned by slang_gpu_render_graph."

/** Reads the published project snapshot only. Never return embedded source or compiler arguments. */
class GpuToolset : McpToolset {
    override fun isExperimental() = false
    override fun alwaysIncluded() = true

    @McpTool(name = "slang_gpu_producers")
    @McpDescription("Cached GPU writes reaching a read event in a capture. Use the digest from slang_gpu_render_graph.")
    suspend fun producers(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the read to trace back to its writers.") event: Long,
    ) = query(capture) { edges(event, true) }

    @McpTool(name = "slang_gpu_consumers")
    @McpDescription("Cached GPU reads reached by a writer event. Includes confidence and copy events.")
    suspend fun consumers(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the write to trace forward to its readers.") event: Long,
    ) = query(capture) { edges(event, false) }

    @McpTool(name = "slang_gpu_resource_info")
    @McpDescription("Resource format, size, observed lifetime and access history by capture digest and resource ID.")
    suspend fun resourceInfo(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("Resource ID from an event in this capture, such as ResourceId::93.") resource: String,
    ) = query(capture) { info(resource) }

    @McpTool(name = "slang_gpu_render_graph")
    @McpDescription("List Slang GPU captures, or page through cached events by digest after an event ID.")
    suspend fun renderGraph(
        @McpDescription("Capture SHA-256 digest. Omit to list indexed captures.") capture: String? = null,
        @McpDescription("Exclusive event ID cursor. Defaults to -1 for the first page.") after: Long = -1,
    ): String {
        val project = currentCoroutineContext().project
        if (capture == null) {
            val fragments = project.service<RuntimeIndex>().snapshot.fragments
            return Gson().toJson(fragments.map { (path, f) ->
                mapOf("capture" to f.digest, "name" to path.substringAfterLast('/').substringAfterLast('\\'),
                    "api" to f.versions.capture.header.api, "events" to f.versions.capture.analysis.events.size)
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
    ) = query(capture) { layouts(resource) }

    @McpTool(name = "slang_gpu_impact")
    @McpDescription("Transitive event dependencies from a captured writer. Reachability does not prove pixel impact.")
    suspend fun impact(
        @McpDescription(CAPTURE_DIGEST) capture: String,
        @McpDescription("RenderDoc event ID of the writer to start tracing downstream dependencies from.") event: Long,
    ) = query(capture) { downstream(event) }

    private suspend fun query(capture: String, operation: GpuQuery.() -> Any): String {
        val project = currentCoroutineContext().project
        val entries = project.service<RuntimeIndex>().snapshot.fragments
        val fragment = entries.values.firstOrNull { it.digest == capture }
            ?: throw McpExpectedError("Capture not indexed. List available digests with slang_gpu_render_graph.")
        val probable = project.service<CaptureRegistry>().state.probable
        return withContext(Dispatchers.Default) {
            val result = GpuQuery(fragment, probable).operation()
            Gson().toJson(mapOf("capture" to capture, "result" to result))
        }
    }
}

internal class GpuQuery(private val fragment: RuntimeFragment, private val probable: Boolean) {
    private val versions = fragment.versions
    private val frame = versions.capture.analysis
    private fun visible(confidence: Confidence) =
        confidence == Confidence.VERIFIED || probable && confidence == Confidence.PROBABLE

    private fun page(rows: Sequence<Any>): Map<String, Any> {
        val items = rows.take(101).toList()
        return mapOf("items" to items.take(100), "truncated" to (items.size > 100))
    }

    fun events(after: Long) = page(frame.events.asSequence().filter { it.id > after })

    fun edges(event: Long, producers: Boolean): Map<String, Any> {
        val links = if (producers) fragment.producers[event] else fragment.consumers[event]
        return page(links.orEmpty().asSequence().filter { visible(it.confidence) }.map {
            mapOf(
                "writer" to it.version.writer?.event, "reader" to it.consumer.event, "copies" to it.version.copies,
                "resource" to it.version.resource, "generation" to it.version.generation, "region" to it.version.region,
                "current" to it.current, "confidence" to it.confidence,
            )
        })
    }

    fun info(resource: String): Map<String, Any?> {
        val history = fragment.events[resource].orEmpty()
        return mapOf("resource" to fragment.byResource[resource], "first" to history.firstOrNull()?.id,
            "last" to history.lastOrNull()?.id, "events" to page(history.asSequence().map { it.id }))
    }

    fun pipelineAt(event: Long): Map<String, Any?> {
        val pass = fragment.byEvent[event] ?: return emptyMap()
        return mapOf("pass" to pass, "shaders" to pass.shaders.map { key ->
            val module = frame.shaders[key]
            val match = versions.matches[key]
            mapOf("stage" to module?.stage, "entry" to module?.entry, "binary" to module?.binary,
                "confidence" to match?.confidence, "current" to match?.current,
                "source" to match?.source?.substringAfterLast('/'))
        })
    }

    fun layouts(resource: String) = page(fragment.events[resource].orEmpty().asSequence().flatMap { event ->
        event.accesses.asSequence().filter { it.resource == resource }.mapNotNull { access ->
            val shader = frame.shaders[access.shader] ?: return@mapNotNull null
            val binding = shader.bindings.singleOrNull {
                it.space == access.space && it.slot == access.slot && it.offsets.isNotEmpty()
            } ?: return@mapNotNull null
            mapOf("event" to event.id, "entry" to shader.entry, "binding" to binding, "range" to access.region,
                "descriptorStride" to access.stride, "current" to versions.matches[access.shader]?.current)
        }
    })

    fun downstream(event: Long): Map<String, Any> {
        // Connections are emitted in consumer order, so one forward sweep computes reachability.
        val reached = mutableMapOf(event to Confidence.VERIFIED)
        for (edge in versions.connections) {
            if (!edge.current || !visible(edge.confidence)) continue
            val from = reached[edge.version.writer?.event] ?: continue
            val id = edge.consumer.event
            reached[id] = maxOf(reached[id] ?: Confidence.UNKNOWN, minOf(from, edge.confidence))
        }
        reached.remove(event)
        return page(reached.asSequence().map { mapOf("event" to it.key, "confidence" to it.value) })
    }
}
