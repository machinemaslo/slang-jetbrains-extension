package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

private val bufferCopies = setOf("vkCmdCopyBuffer", "vkCmdCopyBuffer2", "vkCmdCopyBuffer2KHR")
private val imageCopies = setOf("vkCmdCopyImage", "vkCmdCopyImage2", "vkCmdCopyImage2KHR")

private fun GpuResource.fullSlice(access: ResourceAccess): Boolean {
    val area = access.area ?: return false
    val region = access.region
    if (access.partial || depth > 1 || width <= 0 || height <= 0 ||
        region.mip !in 0 until minOf(mips, 32L) || region.mips != 1L || !region.precise(false) ||
        region.layer + region.layers > layers
    ) return false
    return area.x == 0L && area.y == 0L && area.width == maxOf(1L, width shr region.mip.toInt()) &&
        area.height == maxOf(1L, height shr region.mip.toInt())
}

internal data class Observation(val event: Long, val access: ResourceAccess, val ordinal: Int)

internal class Transfer(
    val previous: Transfer?,
    val event: Long,
    val source: Int,
    val destination: Int,
) {
    fun chain() = generateSequence(this) { it.previous }.toList().asReversed()
}

/** Each entry remembers the last write from a different resource, skipping arbitrarily long runs. */
private class AllocationTimeline {
    private class Entry(val event: Long, val resource: String, val previous: Long)
    private val entries = ArrayList<Entry>()

    fun record(event: Long, resource: String) {
        val last = entries.lastOrNull()
        val other = if (last?.resource == resource) last.previous else last?.event ?: -1L
        entries.add(Entry(event, resource, other))
    }

    fun conflict(resource: String, before: Long): Long {
        var low = 0
        var high = entries.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (entries[middle].event < before) low = middle + 1 else high = middle
        }
        val last = entries.getOrNull(low - 1) ?: return -1
        return if (last.resource == resource) last.previous else last.event
    }
}

internal data class ResourceVersion(
    val resource: String,
    val generation: Int,
    val region: Region,
    val event: Long,
    val writer: Observation?,
    val transfer: Transfer? = null,
    val uncertain: Boolean = false,
    val writeAccess: ResourceAccess? = null,
    val writtenRanges: List<Region> = emptyList(),
    val exactTransfer: Boolean = false,
) {
    val copies get() = transfer?.chain().orEmpty().map { it.event }
}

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

/** Completed blocks never change. Each higher level combines two adjacent blocks. */
private class WriteIndex(private val buffer: Boolean) {
    private val levels = mutableListOf<MutableList<Region>>()

    private fun union(a: Region, b: Region): Region {
        fun span(x: Long, width: Long, y: Long, length: Long): Long {
            val last = maxOf(end(x, width), end(y, length))
            return if (last == Long.MAX_VALUE) 0 else last - minOf(x, y)
        }
        return if (buffer) Region(offset = minOf(a.offset, b.offset), size = span(a.offset, a.size, b.offset, b.size))
        else Region(minOf(a.mip, b.mip), span(a.mip, a.mips, b.mip, b.mips),
            minOf(a.layer, b.layer), span(a.layer, a.layers, b.layer, b.layers))
    }

    fun append(writes: List<ResourceVersion>) {
        var bounds = writes.last().region
        for (i in writes.size - BLOCK until writes.lastIndex) {
            val region = writes[i].region
            if (region != bounds) bounds = union(bounds, region)
        }
        var level = 0
        while (true) {
            if (level == levels.size) levels.add(mutableListOf())
            val entries = levels[level++]
            entries.add(bounds)
            if (entries.size % 2 != 0) return
            bounds = union(entries[entries.lastIndex - 1], bounds)
        }
    }

    fun skip(count: Int, remaining: List<Region>): Int {
        val blocks = count / BLOCK
        for (level in Integer.numberOfTrailingZeros(blocks) downTo 0) {
            val bounds = levels[level][(blocks shr level) - 1]
            if (remaining.none { it.overlaps(bounds, buffer) }) return BLOCK shl level
        }
        return 0
    }
}

private const val BLOCK = 32
private const val MAX_CONTRIBUTORS = 256

/** One per traversal. Small draws need no index; only index wide events with eligible writes. */
internal class EventUses(private val ignoreBarriers: Boolean) {
    private var indexed: FrameEvent? = null
    private val repeated = hashMapOf<String, Boolean>()

    fun sole(event: FrameEvent, ordinal: Int): Boolean {
        val accesses = event.accesses
        val resource = accesses[ordinal].resource
        if (accesses.size <= 16) {
            return accesses.indices.none { other ->
                other != ordinal && accesses[other].resource == resource &&
                    (!ignoreBarriers || accesses[other].mode != AccessMode.BARRIER)
            }
        }
        if (event !== indexed) {
            repeated.clear()
            for ((id, mode) in accesses) {
                if (ignoreBarriers && mode == AccessMode.BARRIER) continue
                repeated[id] = id in repeated
            }
            indexed = event
        }
        return repeated[resource] == false
    }
}

private class ResourceTimeline(val buffer: Boolean) {
    val events = ArrayList<FrameEvent>(1)
    val writes = ArrayList<ResourceVersion>(0)
    var index: WriteIndex? = null
        private set

    fun append(version: ResourceVersion) {
        writes.add(version)
        if (writes.size % BLOCK == 0) {
            val blocks = index ?: WriteIndex(buffer).also { index = it }
            blocks.append(writes)
        }
    }
}

/** RenderDoc event IDs usually have small gaps. Bound storage by event count even for sparse IDs. */
internal class EventIndex(private val events: List<FrameEvent>) {
    private val first = events.firstOrNull()?.id ?: 0L
    private val positions: IntArray?
    private val sparse: Map<Long, Int>?

    init {
        val last = events.lastOrNull()?.id ?: 0L
        val dense = first in 0..last && last - first < minOf(4L * events.size, Int.MAX_VALUE.toLong()) &&
            events.all { it.id in first..last }
        positions = if (dense) IntArray((last - first).toInt() + 1) else null
        if (positions != null) {
            events.forEachIndexed { index, event -> positions[(event.id - first).toInt()] = index + 1 }
            sparse = null
        } else {
            sparse = buildMap {
                events.forEachIndexed { index, event -> put(event.id, index) }
            }
        }
    }

    fun position(id: Long): Int {
        val offsets = positions ?: return sparse?.get(id) ?: -1
        if (id < first || id - first >= offsets.size) return -1
        return offsets[(id - first).toInt()] - 1
    }

    operator fun get(id: Long) = events.getOrNull(position(id))

    fun getValue(id: Long) = get(id) ?: throw NoSuchElementException("Missing event $id")
}

/** Reconstruct reads before writes at each event. No descriptor table alone produces an edge. */
internal class CaptureHistory(val capture: CaptureMetadata, keys: SourceKeys? = null) {
    private val frame = capture.analysis
    val sourceKeys by lazy { keys ?: SourceKeys(frame) }
    val byEvent = EventIndex(frame.events)
    private val timelines = hashMapOf<String, ResourceTimeline>()
    val byResource = frame.resources.associateBy { it.id }
    private val allocations = frame.resources.flatMap { it.allocations.distinct() }.groupingBy { it }.eachCount()
        .filterValues { it > 1 }.mapValues { AllocationTimeline() }
    val connections = RecordedConnections()
    val producers by lazy { ConnectionIndex(this, byReader = true) }
    val consumers by lazy { ConnectionIndex(this, byReader = false) }
    val observations by lazy { RecordedObservations(this) }
    private val limited = hashMapOf<Long, MutableSet<Int>>()
    private val limitedAccesses = hashSetOf<ResourceAccess>()

    fun hasLimitedReads(access: ResourceAccess) = limitedAccesses.isNotEmpty() && access in limitedAccesses

    fun limitedReads(event: Long): Set<Int> = limited[event].orEmpty()

    /** Raw contributors are diagnostic context only, even when a page contains just one writer. */
    fun contributors(event: Long, ordinal: Int, limit: Int): List<ResourceVersion> {
        require(limit in 1..4097)
        if (ordinal !in limitedReads(event)) return emptyList()
        return reaching(byEvent.getValue(event).accesses[ordinal], limit, event)
    }

    fun events(resource: String): List<FrameEvent> = timelines[resource]?.events.orEmpty()

    fun versions(resource: String): List<ResourceVersion> = timelines[resource]?.writes.orEmpty()

    fun sharesAllocation(resource: String) = byResource[resource]?.allocations.orEmpty().any { it in allocations }

    init {
        val candidates = ArrayList<ResourceVersion>(2)
        val uses = EventUses(ignoreBarriers = false)
        for (event in frame.events) {
            ProgressManager.checkCanceled()
            for (access in event.accesses) {
                val timeline = timelines.getOrPut(access.resource) {
                    ResourceTimeline(byResource[access.resource]?.kind == "Buffer")
                }
                if (timeline.events.lastOrNull() !== event) timeline.events.add(event)
            }
            process(event, candidates, uses)
        }
        connections.seal()
    }

    private fun firstWriteAtOrAfter(writes: List<ResourceVersion>, event: Long): Int {
        var low = 0
        var high = writes.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (writes[middle].event < event) low = middle + 1 else high = middle
        }
        return low
    }

    fun versionAt(access: ResourceAccess, event: Long): ResourceVersion? {
        val writes = versions(access.resource)
        var index = firstWriteAtOrAfter(writes, event)
        var result: ResourceVersion? = null
        while (index < writes.size && writes[index].event == event) {
            val version = writes[index++]
            if (version.writeAccess !== access) continue
            if (result != null) return null
            result = version
        }
        return result
    }

    fun reachingBefore(access: ResourceAccess, event: Long) = reaching(access, before = event)

    /** A second contributor proves ambiguity, even if a long history of partial writes precedes it. */
    fun uniqueBefore(access: ResourceAccess, event: Long) =
        reaching(access, limit = 2, before = event).singleOrNull()

    private fun reaching(
        access: ResourceAccess,
        limit: Int = Int.MAX_VALUE,
        before: Long = Long.MAX_VALUE,
        result: MutableList<ResourceVersion> = ArrayList(2),
    ): List<ResourceVersion> {
        result.clear()
        val timeline = timelines[access.resource] ?: return emptyList()
        val buffer = timeline.buffer
        val writes = timeline.writes
        val last = writes.lastOrNull() ?: return emptyList()
        var count = if (last.event < before) writes.size else firstWriteAtOrAfter(writes, before)
        if (count == 0) return emptyList()
        val latest = writes[count - 1]
        val cutoff = byResource[access.resource]?.allocations?.maxOfOrNull {
            allocations[it]?.conflict(access.resource, before) ?: -1L
        } ?: -1L
        if (latest.event <= cutoff) return emptyList()
        if (latest.region == access.region && !latest.partial &&
            access.region.precise(buffer)
        ) {
            result.add(latest)
            return result
        }
        var remaining = listOf(access.region)
        val index = timeline.index
        while (count > 0) {
            if (index != null && count % BLOCK == 0) {
                val skip = index.skip(count, remaining)
                if (skip > 0) {
                    count -= skip
                    continue
                }
            }
            val version = writes[--count]
            if (version.event <= cutoff) break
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

    /** Relative byte ranges are computed once from the compiled module, then rebased on its view. */
    private fun ranges(access: ResourceAccess): List<Region> {
        val resource = byResource[access.resource] ?: return emptyList()
        if (resource.kind != "Buffer" || !access.region.precise(true) ||
            access.region.offset + access.region.size > resource.size
        ) return emptyList()
        val shader = frame.shaders[access.shader] ?: return emptyList()
        val binding = shader.binding(access) ?: return emptyList()
        if (binding.count != 1L || binding.ranges.size !in 1..128 || binding.stride <= 0 ||
            binding.layoutConflict(access) || shader.encoding != "SPIRV"
        ) return emptyList()
        return binding.ranges.map {
            if (!it.precise(true) || it.offset + it.size > access.region.size) return emptyList()
            it.copy(offset = access.region.offset + it.offset)
        }
    }

    private fun exactCopy(event: FrameEvent, source: ResourceAccess, destination: ResourceAccess): Boolean {
        if (capture.degraded || source.resource == destination.resource || source.evidence != "CopySrc" ||
            destination.evidence != "CopyDst" || sharesAllocation(source.resource) || sharesAllocation(destination.resource)
        ) return false
        val from = byResource[source.resource] ?: return false
        val to = byResource[destination.resource] ?: return false
        if (from.kind != to.kind) return false
        if (from.kind == "Buffer") {
            return event.command in bufferCopies && source.region.precise(true) && destination.region.precise(true) &&
                source.region.size == destination.region.size && source.region.offset + source.region.size <= from.size &&
                destination.region.offset + destination.region.size <= to.size
        }
        return event.command in imageCopies && from.kind == "Texture" && from.format.isNotEmpty() &&
            from.format == to.format && source.area == destination.area && from.fullSlice(source) &&
            to.fullSlice(destination) && source.region.layers == destination.region.layers
    }

    private fun process(event: FrameEvent, scratch: MutableList<ResourceVersion>, uses: EventUses) {
        val source = event.accesses.singleOrNull { it.mode == AccessMode.SOURCE }
        val copied = source?.let { reaching(it, limit = 2, result = scratch).singleOrNull() }
        for ((ordinal, access) in event.accesses.withIndex()) {
            if (access.mode != AccessMode.READ && access.mode != AccessMode.MODIFY) continue
            if (access.shader.isEmpty() || !access.evidence.endsWith("_Resource") &&
                !access.evidence.endsWith("_RWResource") && !access.evidence.endsWith("_Constants")
            ) continue
            val prior = versions(access.resource).lastOrNull()
            val reads = if (prior?.event == event.visibleDispatch && access.mode == AccessMode.READ &&
                access.evidence == "PS_RWResource" &&
                frame.shaders[access.shader]?.stage == "Pixel"
            ) ranges(access) else emptyList()
            val covered = prior?.takeIf { version ->
                if (reads.isEmpty() || version.uncertain || version.writtenRanges.isEmpty()) return@takeIf false
                val barriers = byEvent.getValue(version.event).bufferBarriers
                reads.all { read ->
                    version.writtenRanges.any { it.covers(read, true) } &&
                        (barriers.isEmpty() || barriers[access.resource].orEmpty().any {
                            it.precise(true) && it.covers(read, true)
                        })
                }
            }
            val candidates = if (covered == null) {
                reaching(access, limit = MAX_CONTRIBUTORS + 1, result = scratch)
            } else {
                scratch.clear()
                scratch.add(covered)
                scratch
            }
            // Never publish a truncated set of contributors as the causes of a read.
            if (candidates.size > MAX_CONTRIBUTORS) {
                limited.getOrPut(event.id) { linkedSetOf() }.add(ordinal)
                limitedAccesses.add(access)
                continue
            }
            for (index in candidates.indices) {
                val version = candidates[index]
                if (version.writer == null) continue
                val buffer = byResource[access.resource]?.kind == "Buffer"
                val whole = covered == null && version.writtenRanges.isEmpty() && access.resource in byResource &&
                    access.region.precise(buffer) && version.region.precise(buffer) &&
                    version.region.covers(access.region, buffer) && access.mode == AccessMode.READ &&
                    frame.shaders[access.shader]?.supports(access) == true
                val ambiguous = candidates.size != 1 || version.uncertain || capture.degraded || covered == null && !whole
                connections.append(
                    version, event, ordinal, !ambiguous,
                    if (covered != null && !ambiguous) reads else emptyList(),
                )
            }
        }
        for ((ordinal, access) in event.accesses.withIndex()) {
            when (access.mode) {
                AccessMode.WRITE, AccessMode.MODIFY -> {
                    val writer = if (access.shader.isEmpty()) null else Observation(event.id, access, ordinal)
                    // A sole direct output can establish a binding link. All earlier contributors
                    // still participate in reaching(), so overlapping draws remain ambiguous.
                    val writes = if (event.singleGroup && access.mode == AccessMode.WRITE &&
                        access.evidence == "CS_RWResource" && frame.shaders[access.shader]?.stage == "Compute" &&
                        uses.sole(event, ordinal)
                    ) ranges(access) else emptyList()
                    val uncertain = writes.isEmpty() && (access.mode == AccessMode.MODIFY ||
                        access.partial && !access.directColor || frame.shaders[access.shader]?.supports(access) != true)
                    write(event, access, writer, uncertain, writtenRanges = writes)
                }
                AccessMode.DESTINATION -> {
                    // Copy descriptions may omit rectangles or buffer offsets. Retain the chain as partial evidence.
                    val exact = source != null && exactCopy(event, source, access)
                    val complete = exact && copied != null && !copied.uncertain && !copied.partial &&
                        copied.region.covers(source.region, byResource[source.resource]?.kind == "Buffer")
                    val transfer = copied?.writer?.let {
                        Transfer(copied.transfer, event.id, event.accesses.indexOfFirst { it === source }, ordinal)
                    }
                    write(event, access, copied?.writer, !complete, transfer, exactTransfer = exact)
                }
                AccessMode.INVALIDATE -> write(event, access, null, true)
                else -> Unit
            }
        }
    }

    private fun write(
        event: FrameEvent,
        access: ResourceAccess,
        writer: Observation?,
        uncertain: Boolean,
        transfer: Transfer? = null,
        writtenRanges: List<Region> = emptyList(),
        exactTransfer: Boolean = false,
    ) {
        val resource = access.resource
        val timeline = timelines.getValue(resource)
        val versions = timeline.writes
        val shared = sharesAllocation(resource)
        val simultaneous = versions.lastOrNull()?.event == event.id
        timeline.append(ResourceVersion(
            resource, versions.size + 1, access.region, event.id, writer, transfer,
            uncertain || simultaneous || shared, access, writtenRanges, exactTransfer,
        ))
        if (!shared) return
        // A shared heap does not prove overlapping allocations. Never manufacture a cross-resource producer.
        for (allocation in byResource.getValue(resource).allocations) {
            allocations[allocation]?.record(event.id, resource)
        }
    }
}
