package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.model.Confidence
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

internal data class Observation(val event: Long, val access: ResourceAccess, val match: ShaderMatch, val ordinal: Int)

internal data class ResourceVersion(
    val resource: String,
    val generation: Int,
    val region: Region,
    val event: Long,
    val writer: Observation?,
    val copies: List<Long> = emptyList(),
    val uncertain: Boolean = false,
    val writeAccess: ResourceAccess? = null,
    val transferIndices: List<Pair<Int, Int>> = emptyList(),
)

internal data class RuntimeConnection(
    val capture: String,
    val version: ResourceVersion,
    val consumer: Observation,
    val confidence: Confidence,
    val current: Boolean,
)

private fun end(start: Long, length: Long) =
    if (length <= 0 || length > Long.MAX_VALUE - start) Long.MAX_VALUE else start + length

private fun Region.overlaps(other: Region, buffer: Boolean) = if (buffer) {
    offset < end(other.offset, other.size) && other.offset < end(offset, size)
} else {
    mip < end(other.mip, other.mips) && other.mip < end(mip, mips) &&
        layer < end(other.layer, other.layers) && other.layer < end(layer, layers)
}

private fun Region.covers(other: Region, buffer: Boolean) = if (buffer) {
    offset <= other.offset && end(offset, size) >= end(other.offset, other.size)
} else {
    mip <= other.mip && end(mip, mips) >= end(other.mip, other.mips) &&
        layer <= other.layer && end(layer, layers) >= end(other.layer, other.layers)
}

private fun Region.precise(buffer: Boolean): Boolean {
    fun valid(start: Long, length: Long) = start >= 0 && length > 0 && length < Long.MAX_VALUE - start
    return if (buffer) valid(offset, size) else valid(mip, mips) && valid(layer, layers)
}

/** Subtract a newer write from the still-unexplained portion of a read. */
private fun Region.subtract(write: Region, buffer: Boolean): List<Region> {
    if (!overlaps(write, buffer)) return listOf(this)
    if (write.covers(this, buffer)) return emptyList()
    if (!precise(buffer) || !write.precise(buffer)) return listOf(this)
    return buildList {
        if (buffer) {
            if (offset < write.offset) add(copy(size = write.offset - offset))
            val right = write.offset + write.size
            val end = offset + this@subtract.size
            if (right < end) add(copy(offset = right, size = end - right))
        } else {
            val first = maxOf(mip, write.mip)
            val last = minOf(mip + mips, write.mip + write.mips)
            if (mip < first) add(copy(mips = first - mip))
            if (last < mip + mips) add(copy(mip = last, mips = mip + mips - last))
            val middle = copy(mip = first, mips = last - first)
            if (layer < write.layer) add(middle.copy(layers = write.layer - layer))
            val end = write.layer + write.layers
            if (end < layer + layers) add(middle.copy(layer = end, layers = layer + layers - end))
        }
    }
}

/** Reconstruct reads before writes at each event. No descriptor table alone produces an edge. */
internal class ResourceVersions(
    val capture: CaptureMetadata,
    workspace: ShaderWorkspace,
    configuration: String,
) {
    private val frame = capture.analysis
    val matches = frame.shaders.mapValues { (_, module) -> workspace.match(module, configuration) }
    val byResource = frame.resources.associateBy { it.id }
    private val aliases = frame.resources.flatMap { resource -> resource.allocations.map { it to resource.id } }
        .groupBy({ it.first }, { it.second })
    private val history = hashMapOf<String, MutableList<ResourceVersion>>()
    private val edges = mutableListOf<RuntimeConnection>()
    val connections: List<RuntimeConnection> = edges

    fun versions(resource: String): List<ResourceVersion> = history[resource].orEmpty()

    fun verifiedMatch(key: String) = matches[key]?.takeIf { it.current && it.confidence == Confidence.VERIFIED }

    fun sharesAllocation(resource: String) = byResource[resource]?.allocations.orEmpty().any { allocation ->
        aliases[allocation].orEmpty().any { it != resource }
    }

    init {
        for (event in frame.events) {
            ProgressManager.checkCanceled()
            process(event)
        }
    }

    private fun writesBefore(access: ResourceAccess, event: Long): List<ResourceVersion> {
        val writes = versions(access.resource)
        var low = 0
        var high = writes.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (writes[middle].event < event) low = middle + 1 else high = middle
        }
        return writes.subList(0, low)
    }

    fun reachingBefore(access: ResourceAccess, event: Long) = reaching(access, writesBefore(access, event))

    /** A second contributor proves ambiguity, even if a long history of partial writes precedes it. */
    fun uniqueBefore(access: ResourceAccess, event: Long) =
        reaching(access, writesBefore(access, event), limit = 2).singleOrNull()

    private fun reaching(
        access: ResourceAccess,
        writes: List<ResourceVersion> = versions(access.resource),
        limit: Int = Int.MAX_VALUE,
    ): List<ResourceVersion> {
        val buffer = byResource[access.resource]?.kind == "Buffer"
        val latest = writes.lastOrNull() ?: return emptyList()
        if (latest.region == access.region && !latest.partial &&
            access.region.precise(buffer)
        ) return listOf(latest)
        val result = mutableListOf<ResourceVersion>()
        var remaining = listOf(access.region)
        for (version in writes.asReversed()) {
            if (remaining.none { it.overlaps(version.region, buffer) }) continue
            // A discard cuts off older writes but supplies no values to a subsequent draw.
            // Keep it visible when the read itself has no later write for the requested range.
            if (version.writeAccess?.evidence != "Discard" ||
                result.none { it.writeAccess != null && it.region.precise(buffer) && it.region.covers(access.region, buffer) }
            ) {
                result.add(version)
                if (result.size == limit) break
            }
            if (!version.partial) {
                remaining = remaining.flatMap { it.subtract(version.region, buffer) }
                if (remaining.isEmpty()) break
                if (remaining.size > 1024) return emptyList()
            }
        }
        return result
    }

    private val ResourceVersion.partial: Boolean
        get() = writeAccess?.partial == true &&
            !(writeAccess.mode == AccessMode.DESTINATION && writeAccess.region.size > 0)

    private fun process(event: FrameEvent) {
        val source = event.accesses.singleOrNull { it.mode == AccessMode.SOURCE }
        val copied = source?.let { reaching(it, limit = 2).singleOrNull() }
        for ((ordinal, access) in event.accesses.withIndex()) {
            if (access.mode != AccessMode.READ && access.mode != AccessMode.MODIFY) continue
            if (access.shader.isEmpty() || !access.evidence.endsWith("_Resource") &&
                !access.evidence.endsWith("_RWResource") && !access.evidence.endsWith("_Constants")
            ) continue
            val candidates = reaching(access)
            for (version in candidates) {
                val writer = version.writer ?: continue
                val consumer = observation(event, access, ordinal)
                val buffer = byResource[access.resource]?.kind == "Buffer"
                val ambiguous = candidates.size != 1 || version.uncertain || capture.degraded ||
                    access.resource !in byResource ||
                    !access.region.precise(buffer) || !version.region.precise(buffer) ||
                    !version.region.covers(access.region, buffer) || access.mode == AccessMode.MODIFY ||
                    frame.shaders[access.shader]?.supports(access) != true
                val current = writer.match.current && consumer.match.current
                val weakest = minOf(writer.match.confidence, consumer.match.confidence)
                val confidence = if (ambiguous || !current) minOf(weakest, Confidence.PROBABLE) else weakest
                edges.add(RuntimeConnection(capture.sha256, version, consumer, confidence, current))
            }
        }
        for ((ordinal, access) in event.accesses.withIndex()) {
            when (access.mode) {
                AccessMode.WRITE, AccessMode.MODIFY -> {
                    val writer = if (access.shader.isEmpty()) null else observation(event, access, ordinal)
                    // A sole direct output can establish a binding link. All earlier contributors
                    // still participate in reaching(), so overlapping draws remain ambiguous.
                    val uncertain = access.mode == AccessMode.MODIFY || access.partial && !access.directColor ||
                        frame.shaders[access.shader]?.supports(access) != true
                    write(event, access, writer, uncertain)
                }
                AccessMode.DESTINATION -> {
                    // Copy descriptions may omit rectangles or buffer offsets. Retain the chain as partial evidence.
                    val pair = event.accesses.indexOfFirst { it === source } to ordinal
                    write(event, access, copied?.writer, true, copied?.copies.orEmpty() + event.id,
                        copied?.transferIndices.orEmpty() + pair)
                }
                AccessMode.INVALIDATE -> write(event, access, null, true)
                else -> Unit
            }
        }
    }

    private fun observation(event: FrameEvent, access: ResourceAccess, ordinal: Int) =
        Observation(event.id, access, matches[access.shader] ?: ShaderMatch(), ordinal)

    private fun write(
        event: FrameEvent,
        access: ResourceAccess,
        writer: Observation?,
        uncertain: Boolean,
        copies: List<Long> = emptyList(),
        transferIndices: List<Pair<Int, Int>> = emptyList(),
    ) {
        val resource = access.resource
        val versions = history.getOrPut(resource) { mutableListOf() }
        val shared = sharesAllocation(resource)
        val simultaneous = versions.lastOrNull()?.event == event.id
        versions.add(ResourceVersion(
            resource, versions.size + 1, access.region, event.id, writer, copies,
            uncertain || simultaneous || shared, access, transferIndices,
        ))
        if (!shared) return
        // A shared heap does not prove overlapping allocations. Never manufacture a cross-resource producer.
        for (allocation in byResource.getValue(resource).allocations) {
            for (alias in aliases.getValue(allocation)) {
                val previous = history[alias] ?: continue
                if (previous.lastOrNull()?.event == event.id) continue
                previous.add(ResourceVersion(alias, previous.size + 1, Region(), event.id, null, uncertain = true))
            }
        }
    }
}
