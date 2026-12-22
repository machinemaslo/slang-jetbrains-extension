package slanglsp.gpu

import com.intellij.openapi.progress.ProgressManager
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal data class Observation(val event: Long, val access: ResourceAccess, val match: ShaderMatch)

internal data class ResourceVersion(
    val resource: String,
    val generation: Int,
    val region: Region,
    val event: Long,
    val writer: Observation?,
    val copies: List<Long> = emptyList(),
    val uncertain: Boolean = false,
    val writeAccess: ResourceAccess? = null,
)

internal data class RuntimeConnection(
    val capture: String,
    val version: ResourceVersion,
    val consumer: Observation,
    val confidence: Confidence,
    val current: Boolean,
)

private data class Span(val start: Long, val length: Long) {
    val end = if (length <= 0 || length > Long.MAX_VALUE - start) Long.MAX_VALUE else start + length
    fun overlaps(other: Span) = start < other.end && other.start < end
    fun contains(other: Span) = start <= other.start && end >= other.end
}

private fun Region.axes(buffer: Boolean) = if (buffer) {
    listOf(Span(offset, size))
} else {
    listOf(Span(mip, mips), Span(layer, layers))
}

private fun Region.overlaps(other: Region, buffer: Boolean) =
    axes(buffer).zip(other.axes(buffer)).all { (a, b) -> a.overlaps(b) }

private fun Region.covers(other: Region, buffer: Boolean) = this == other ||
    axes(buffer).zip(other.axes(buffer)).all { (a, b) -> a.contains(b) }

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
    val matches = frame.shaders.mapValues { (id, module) -> workspace.match(id, module, configuration) }
    private val inventory = frame.resources.associateBy { it.id }
    private val aliases = frame.resources.flatMap { resource -> resource.allocations.map { it to resource.id } }
        .groupBy({ it.first }, { it.second })
    private val history = hashMapOf<String, MutableList<ResourceVersion>>()
    private val edges = mutableListOf<RuntimeConnection>()
    val connections: List<RuntimeConnection> get() = edges

    fun versions(resource: String): List<ResourceVersion> = history[resource].orEmpty()

    init {
        for (event in frame.events) {
            ProgressManager.checkCanceled()
            process(event)
        }
    }

    /** Reuse the same range and overwrite rules for transfers without consulting future writes. */
    internal fun reachingBefore(access: ResourceAccess, event: Long): List<ResourceVersion> {
        val writes = versions(access.resource)
        var low = 0
        var high = writes.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (writes[middle].event < event) low = middle + 1 else high = middle
        }
        return reaching(access, writes.subList(0, low))
    }

    private fun reaching(
        access: ResourceAccess,
        writes: List<ResourceVersion> = versions(access.resource),
    ): List<ResourceVersion> {
        val buffer = inventory[access.resource]?.kind == "Buffer"
        val latest = writes.lastOrNull() ?: return emptyList()
        if (latest.region == access.region && !latest.partial &&
            access.region.precise(buffer)
        ) return listOf(latest)
        val result = mutableListOf<ResourceVersion>()
        var remaining = listOf(access.region)
        for (version in writes.asReversed()) {
            if (remaining.none { it.overlaps(version.region, buffer) }) continue
            result.add(version)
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
        val copied = source?.let { reaching(it).singleOrNull() }
        for (access in event.accesses) {
            if (access.mode != AccessMode.READ && access.mode != AccessMode.MODIFY) continue
            if (access.shader.isEmpty() || !access.evidence.endsWith("_Resource") &&
                !access.evidence.endsWith("_RWResource") && !access.evidence.endsWith("_Constants")
            ) continue
            val candidates = reaching(access)
            for (version in candidates) {
                val writer = version.writer ?: continue
                val consumer = observation(event, access)
                val buffer = inventory[access.resource]?.kind == "Buffer"
                val ambiguous = candidates.size != 1 || version.uncertain || capture.degraded ||
                    access.resource !in inventory ||
                    !access.region.precise(buffer) || !version.region.precise(buffer) ||
                    !version.region.covers(access.region, buffer) || access.mode == AccessMode.MODIFY ||
                    access.evidence.startsWith("All_") || !supports(access, frame.shaders[access.shader])
                val current = writer.match.current && consumer.match.current
                val weakest = minOf(writer.match.confidence, consumer.match.confidence)
                val confidence = if (ambiguous || !current) minOf(weakest, Confidence.PROBABLE) else weakest
                edges.add(RuntimeConnection(capture.sha256, version, consumer, confidence, current))
            }
        }
        for (access in event.accesses) {
            when (access.mode) {
                AccessMode.WRITE, AccessMode.MODIFY -> {
                    val writer = if (access.shader.isEmpty()) null else observation(event, access)
                    val uncertain = access.mode == AccessMode.MODIFY || access.partial ||
                        !supports(access, frame.shaders[access.shader])
                    write(event, access, writer, uncertain)
                }
                AccessMode.DESTINATION -> {
                    // Copy descriptions may omit rectangles or buffer offsets. Retain the chain as partial evidence.
                    write(event, access, copied?.writer, true, copied?.copies.orEmpty() + event.id)
                }
                AccessMode.INVALIDATE -> write(event, access, null, true)
                else -> Unit
            }
        }
    }

    private fun observation(event: FrameEvent, access: ResourceAccess) =
        Observation(event.id, access, matches[access.shader] ?: ShaderMatch())

    private fun supports(access: ResourceAccess, shader: ShaderModule?): Boolean {
        if (shader == null) return false
        if (access.mode == AccessMode.WRITE) {
            return shader.stage == "Pixel" && access.evidence == "ColorTarget" &&
                shader.outputs.count { it.system == "ColorOutput" && it.slot == access.slot } == 1
        }
        val stage = when (shader.stage) {
            "Pixel" -> "PS"
            "Compute" -> "CS"
            "Vertex" -> "VS"
            "Hull" -> "HS"
            "Domain" -> "DS"
            "Geometry" -> "GS"
            "Mesh" -> "MS"
            "Task" -> "TS"
            else -> return false
        }
        return access.evidence == "${stage}_Resource" && shader.bindings.count {
            it.kind == "read" && it.slot == access.slot && it.space == access.space &&
                access.element in 0 until it.count
        } == 1
    }

    private fun write(
        event: FrameEvent,
        access: ResourceAccess,
        writer: Observation?,
        uncertain: Boolean,
        copies: List<Long> = emptyList(),
    ) {
        val resource = access.resource
        val versions = history.getOrPut(resource) { mutableListOf() }
        val shared = inventory[resource]?.allocations.orEmpty().flatMap { aliases[it].orEmpty() }.distinct() - resource
        val simultaneous = versions.lastOrNull()?.event == event.id
        versions.add(ResourceVersion(
            resource, versions.size + 1, access.region, event.id, writer, copies,
            uncertain || simultaneous || shared.isNotEmpty(), access,
        ))
        // A shared heap does not prove overlapping allocations. Never manufacture a cross-resource producer.
        for (alias in shared) {
            val previous = history[alias] ?: continue
            if (previous.lastOrNull()?.event == event.id) continue
            previous.add(ResourceVersion(alias, previous.size + 1, Region(), event.id, null, uncertain = true))
        }
    }
}
