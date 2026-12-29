package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import it.unimi.dsi.fastutil.ints.IntArrayList
import java.util.PriorityQueue
import slanglsp.gpu.model.Endpoint
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess

private val siteOrder = compareBy<CapturedSite>({ it.path }, { it.event }, { it.ordinal })

/** An ordinal resolves the resource, view and subrange within exactly one immutable mapping. */
internal data class CaptureSelection(
    val instance: String, val site: CapturedSite, val beforeModification: Boolean, val record: Long,
)

internal fun RuntimeFragment.selection(site: CapturedSite, beforeModification: Boolean = false, record: Long = 0): CaptureSelection {
    val event = byEvent.getValue(site.event)
    require(site.ordinal == -1 || site.ordinal in event.accesses.indices)
    require(record >= 0)
    val modify = beforeModification && event.accesses.getOrNull(site.ordinal)?.mode == AccessMode.MODIFY
    return CaptureSelection(instance, site, modify, record)
}

internal fun ResourceAccess.sampleBefore(beforeModification: Boolean = false) =
    mode == AccessMode.READ || mode == AccessMode.SOURCE || mode == AccessMode.MODIFY && beforeModification

internal fun concatenate(parts: List<List<CapturedSite>>): List<CapturedSite> {
    if (parts.size <= 1) return parts.singleOrNull().orEmpty()
    val starts = IntArray(parts.size)
    for (i in 1 until parts.size) starts[i] = starts[i - 1] + parts[i - 1].size
    return object : AbstractList<CapturedSite>() {
        override val size = starts.last() + parts.last().size
        override fun get(index: Int): CapturedSite {
            if (index !in indices) throw IndexOutOfBoundsException(index)
            val position = starts.binarySearch(index)
            val part = if (position >= 0) position else position.inv() - 1
            return parts[part][index - starts[part]]
        }
    }
}

private fun List<CapturedSite>.selectRows(positions: IntArrayList): List<CapturedSite> {
    if (positions.size == size) return this
    return object : AbstractList<CapturedSite>() {
        override val size = positions.size
        override fun get(index: Int) = this@selectRows[positions.getInt(index)]
    }
}

/** Merge ordered slices by reference. Only the source slice and row number survive the merge. */
private fun mergeSites(sets: List<Set<CapturedSite>>): List<CapturedSite> {
    val parts = sets.filter { it.isNotEmpty() }.map {
        when (it) {
            is OrderedSites -> it.rows
            is MergedSites -> it.rows
            else -> it.sortedWith(siteOrder)
        }
    }
    if (parts.size <= 1) return parts.singleOrNull().orEmpty()
    class Cursor(val part: Int) {
        var index = 0
        var site = parts[part][index]
    }
    val queue = PriorityQueue<Cursor> { a, b -> siteOrder.compare(a.site, b.site) }
    for (part in parts.indices) queue.add(Cursor(part))
    val slices = IntArrayList()
    val positions = IntArrayList()
    var last: CapturedSite? = null
    while (queue.isNotEmpty()) {
        val cursor = queue.remove()
        if (cursor.site != last) {
            if (positions.size % 1024 == 0) ProgressManager.checkCanceled()
            slices.add(cursor.part)
            positions.add(cursor.index)
            last = cursor.site
        }
        cursor.index++
        if (cursor.index < parts[cursor.part].size) {
            cursor.site = parts[cursor.part][cursor.index]
            queue.add(cursor)
        }
    }
    return object : AbstractList<CapturedSite>() {
        override val size = positions.size
        override fun get(index: Int) = parts[slices.getInt(index)][positions.getInt(index)]
    }
}

private fun examplesOf(parts: List<Set<CapturedSite>>): List<CapturedSite> = buildList {
    for (part in parts) {
        when (part) {
            is OrderedSites -> for (group in part.parts) add(group.rows.first())
            is MergedSites -> addAll(part.examples)
            else -> addAll(part)
        }
    }
}

private class MergedSites(parts: List<Set<CapturedSite>>) : AbstractSet<CapturedSite>() {
    val rows = mergeSites(parts)
    val examples = examplesOf(parts)
    override val size get() = rows.size
    override fun iterator() = rows.iterator()
    override fun contains(element: CapturedSite) = rows.binarySearch(element, siteOrder) >= 0
}

internal abstract class OrderedSites : AbstractSet<CapturedSite>() {
    abstract val parts: List<RecordedSiteSet>
    abstract val rows: List<CapturedSite>
    override val size get() = rows.size
    override fun iterator() = rows.iterator()
    override fun contains(element: CapturedSite) = rows.binarySearch(element, siteOrder) >= 0
}

internal class RecordedSiteSet(
    val path: String, private val recorded: RecordedSites, val inspection: Inspection?,
) : OrderedSites() {
    override val parts get() = listOf(this)
    val distinctEvents get() = recorded.distinctEvents
    override val rows = object : AbstractList<CapturedSite>() {
        override val size = recorded.size
        override fun get(index: Int): CapturedSite {
            if (index !in indices) throw IndexOutOfBoundsException(index)
            return CapturedSite(path, recorded.event(index), recorded.ordinal(index))
        }
    }
}

/** A record and its fields often share every slice. Hashing a slice by value visits every draw. */
private class SiteSlices(private val sets: List<Set<CapturedSite>>) {
    override fun hashCode() = sets.fold(1) { hash, set -> 31 * hash + System.identityHashCode(set) }

    override fun equals(other: Any?) = other is SiteSlices && sets.size == other.sets.size &&
        sets.indices.all { sets[it] === other.sets[it] }
}

internal class SiteBuckets {
    private val groups = hashMapOf<Int, MutableList<Set<CapturedSite>>>()

    fun add(offset: Int, sites: Set<CapturedSite>) {
        groups.getOrPut(offset) { arrayListOf() }.add(sites)
    }

    fun build(): Map<Int, Set<CapturedSite>> {
        val shared = hashMapOf<SiteSlices, Set<CapturedSite>>()
        return groups.mapValues { (_, sets) ->
            sets.singleOrNull() ?: shared.getOrPut(SiteSlices(sets)) { combine(sets) }
        }
    }

    private fun combine(sets: List<Set<CapturedSite>>): Set<CapturedSite> {
        if (sets.all { it is RecordedSiteSet }) {
            val sorted = sets.filterIsInstance<RecordedSiteSet>().sortedBy { it.path }
            if (sorted.distinctBy { it.path }.size == sorted.size) {
                return object : OrderedSites() {
                    override val parts = sorted
                    override val rows = concatenate(parts.map { it.rows })
                }
            }
        }
        return MergedSites(sets)
    }
}

internal enum class Inspection { TEXTURE, BUFFER, HISTORY }

internal fun GpuResource.inspection(access: ResourceAccess): Inspection {
    val region = access.region
    if (kind == "Texture" && width in 1..Int.MAX_VALUE.toLong() && height in 1..Int.MAX_VALUE.toLong() &&
        mips in 1..32 && region.mip in 0 until mips && maxOf(layers, depth) <= Int.MAX_VALUE &&
        region.layer in 0 until maxOf(layers, depth shr region.mip.toInt(), 1L)
    ) return Inspection.TEXTURE
    if (kind == "Buffer" && region.offset in 0 until size && region.size in 0..size - region.offset) {
        return Inspection.BUFFER
    }
    return Inspection.HISTORY
}

/** One ordered index per distinct set of declarations, shared by all references to them. */
internal class IndexedSites(
    private val sites: List<CapturedSite>,
    inspect: (CapturedSite) -> Inspection?,
    recorded: OrderedSites? = null,
    val examples: List<CapturedSite> = recorded?.parts?.map { it.rows.first() } ?: sites,
) : AbstractList<CapturedSite>() {
    override val size get() = sites.size
    override fun get(index: Int) = sites[index]
    private val groups: Map<Inspection, Map<String, List<CapturedSite>>> = recorded?.parts
        ?.filter { it.inspection != null }?.groupBy { checkNotNull(it.inspection) }
        ?.mapValues { (_, parts) -> parts.associate { it.path to it.rows } }
        ?: buildMap<Inspection, MutableMap<String, IntArrayList>> {
        for ((index, site) in sites.withIndex()) {
            if (index % 1024 == 0) ProgressManager.checkCanceled()
            val kind = inspect(site) ?: continue
            getOrPut(kind) { linkedMapOf() }.getOrPut(site.path) { IntArrayList() }.add(index)
        }
    }.mapValues { (_, byPath) -> byPath.mapValues { sites.selectRows(it.value) } }
    val available = groups.mapValues { it.value.keys }

    fun eligible(kind: Inspection, ready: (String) -> Boolean): List<CapturedSite> {
        val parts = groups[kind]?.filterKeys(ready)?.values?.toList() ?: return emptyList()
        return concatenate(parts)
    }
    val events = if (recorded?.parts?.all { it.distinctEvents } == true) sites else distinctEvents()

    private fun distinctEvents(): List<CapturedSite> {
        var previous: CapturedSite? = null
        var distinct: IntArrayList? = null
        for ((index, site) in sites.withIndex()) {
            if (index % 1024 == 0) ProgressManager.checkCanceled()
            if (site.event == previous?.event && site.path == previous.path) {
                if (distinct == null) distinct = IntArrayList(index).apply { for (i in 0 until index) add(i) }
            } else distinct?.add(index)
            previous = site
        }
        return distinct?.let { sites.selectRows(it) } ?: sites
    }

    fun position(site: CapturedSite, rows: List<CapturedSite> = sites): Int {
        val index = rows.binarySearch(site, siteOrder)
        if (index >= 0) return index
        val first = rows.binarySearch(site.copy(ordinal = -1), siteOrder)
        val start = if (first >= 0) first else first.inv()
        val candidate = rows.getOrNull(start)
        return if (candidate?.path == site.path && candidate.event == site.event) start else -1
    }

    /** Prefer the exact binding, then the selected event, then its capture. All slices stay ordered. */
    fun context(site: CapturedSite, rows: List<CapturedSite> = sites): List<CapturedSite>? {
        fun bound(key: CapturedSite): Int {
            val index = rows.binarySearch(key, siteOrder)
            return if (index >= 0) index else index.inv()
        }
        if (site.ordinal >= 0 && rows.binarySearch(site, siteOrder) >= 0) return listOf(site)
        val start = bound(site.copy(ordinal = -1))
        val first = rows.getOrNull(start)
        if (first?.path == site.path && first.event == site.event) {
            return rows.subList(start, bound(site.copy(ordinal = Int.MAX_VALUE)))
        }
        val from = bound(CapturedSite(site.path, Long.MIN_VALUE, -1))
        if (rows.getOrNull(from)?.path != site.path) return null
        return rows.subList(from, bound(CapturedSite(site.path, Long.MAX_VALUE, Int.MAX_VALUE)))
    }
}

internal fun indexSites(
    sites: Map<Int, Set<CapturedSite>>,
    invocations: Map<Int, Set<CapturedSite>>,
    endpoints: Map<Int, Set<Endpoint>>,
    inspect: (CapturedSite) -> Inspection? = { null },
): Map<Int, IndexedSites> {
    val shared = hashMapOf<SiteSlices, IndexedSites>()
    val offsets = buildSet {
        addAll(sites.keys)
        addAll(invocations.keys)
        addAll(endpoints.keys)
    }
    return offsets.associateWith { offset ->
        val declarations = buildSet {
            if (offset in sites || offset in invocations) add(offset)
            for (endpoint in endpoints[offset].orEmpty()) add(endpoint.fact.offset)
        }.sorted()
        val entries = buildList {
            for (id in declarations) {
                sites[id]?.let { add(it) }
                invocations[id]?.let { add(it) }
            }
        }
        shared.getOrPut(SiteSlices(entries)) {
            val single = entries.singleOrNull() as? OrderedSites
            if (single != null) IndexedSites(single.rows, inspect, single)
            else IndexedSites(mergeSites(entries), inspect, examples = examplesOf(entries))
        }
    }
}

internal class EventConnections(private val versions: ResourceVersions, private val index: ConnectionIndex) {
    operator fun get(id: Long) = index.lookup(id, versions.connections)
}

/** All indexes belong to one immutable mapping. Queries never trigger replay or source resolution. */
internal class CaptureQueries(private val versions: ResourceVersions) {
    private val events = versions.capture.analysis.events
    val producers = EventConnections(versions, versions.history.producers)
    val consumers = EventConnections(versions, versions.history.consumers)

    fun history(resource: String) = versions.history.events(resource)

    fun eventsAfter(after: Long): List<FrameEvent> {
        val index = events.binarySearchBy(after) { it.id }
        return events.subList(if (index < 0) index.inv() else index + 1, events.size)
    }
}
