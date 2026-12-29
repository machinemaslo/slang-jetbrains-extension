package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import slanglsp.gpu.model.CaptureAccess
import slanglsp.gpu.model.CaptureReference
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.model.Evidence
import slanglsp.gpu.model.Link
import slanglsp.gpu.model.Origin
import slanglsp.gpu.model.Reason

/** Only requested evidence expands into access details. This object retains no project or PSI. */
internal class CaptureReferences(val path: String, private val refresh: Long, val history: CaptureHistory) {
    private fun accessAt(event: Long, ordinal: Int): CaptureAccess {
        val access = history.byEvent.getValue(event).accesses[ordinal]
        val shader = history.capture.analysis.shaders[access.shader]
        val region = access.region
        return CaptureAccess(event, ordinal, access.resource, shader?.stage.orEmpty(), shader?.address(access),
            access.view, region.mip, region.mips, region.layer, region.layers, region.offset, region.size, access.aspect)
    }

    fun reference(event: Long, ordinal: Int, route: ResourceVersion? = null): CaptureReference {
        val access = history.byEvent.getValue(event).accesses[ordinal]
        val version = route ?: history.versionAt(access, event) ?: history.uniqueBefore(access, event)
        return CaptureReference(
            path, history.capture.sha256, refresh, accessAt(event, ordinal), version?.generation,
            version?.writer?.let { accessAt(it.event, it.ordinal) },
            version?.transfer?.let { RecordedTransfers(it, ::accessAt) },
        )
    }
}

internal class MappedRun(
    private val references: CaptureReferences,
    private val start: Int,
    val size: Int,
    val output: Endpoint,
    val input: Endpoint,
    val confidence: Confidence,
) {
    val capture get() = references.path
    val copied get() = references.history.connections[start].version.transfer != null

    fun link(index: Int, outgoing: Boolean): Link {
        val edge = references.history.connections[start + index]
        val reader = edge.consumer
        val reference = references.reference(reader.event, reader.ordinal, edge.version)
        val reason = when {
            edge.version.transfer != null -> Reason.COPY
            confidence == Confidence.VERIFIED -> Reason.DIRECT
            else -> Reason.UNCERTAIN_ACCESS
        }
        val evidence = Evidence(Origin.CAPTURE, confidence, reason, references.path, capture = reference)
        return Link(output, input, edge.version.resource, evidence, outgoing)
    }
}

/** Runs are disjoint by capture, event, access ordinal, version and direction. */
internal class RecordedLinks(private val segments: List<Segment>) : AbstractSet<Link>() {
    class Segment(val run: MappedRun, val outgoing: Boolean)
    private data class Destination(
        val output: Endpoint, val input: Endpoint, val outgoing: Boolean, val confidence: Confidence,
        val capture: String, val copied: Boolean,
    )

    override val size = segments.sumOf { it.run.size }
    private val examples = if (size <= 64) segments else segments.distinctBy { segment ->
        val run = segment.run
        Destination(run.output, run.input, segment.outgoing, run.confidence, run.capture, run.copied)
    }
    override fun iterator() = iterator {
        for (segment in segments) {
            val run = segment.run
            for (index in 0 until run.size) {
                if (index % 1024 == 0) ProgressManager.checkCanceled()
                yield(run.link(index, segment.outgoing))
            }
        }
    }

    /** Navigation needs distinct destinations. The complete event list stays available through this set. */
    fun representatives(): Iterable<Link> = if (size <= 64) this else examples.map { it.run.link(0, it.outgoing) }

    fun appendTo(target: MutableList<Segment>) {
        target.addAll(segments)
    }
}

/** Keep repeated event labels in recording order without creating a route object per draw. */
internal class RouteGroup(val capture: String, val destination: Endpoint?, val events: List<Long>, val outgoing: Boolean)

internal class RouteRows {
    private val events = linkedMapOf<Pair<Endpoint?, Boolean>, MutableList<List<Long>>>()

    fun add(target: Endpoint?, ids: List<Long>, outgoing: Boolean = false) {
        events.getOrPut(target to outgoing) { arrayListOf() }.add(ids)
    }

    fun groups(path: String) = events.map { (target, parts) ->
        // A run can contain several accesses at one event. Keep the packed view when already distinct.
        val ids = parts.singleOrNull()?.takeIf { part ->
            (1 until part.size).all { i ->
                if (i % 4096 == 0) ProgressManager.checkCanceled()
                part[i - 1] < part[i]
            }
        } ?: run {
            val unique = LongLinkedOpenHashSet()
            for (part in parts) {
                for (i in part.indices) {
                    if (i % 4096 == 0) ProgressManager.checkCanceled()
                    unique.add(part[i])
                }
            }
            LongArrayList.wrap(unique.toLongArray())
        }
        RouteGroup(path, target.first, ids, target.second)
    }
}

internal class ConnectionEvents(
    private val edges: RecordedConnections, private val start: Int, override val size: Int,
    private val readers: Boolean,
) : AbstractList<Long>() {
    override fun get(index: Int): Long {
        if (index !in indices) throw IndexOutOfBoundsException(index)
        return if (readers) edges.event(start + index).id else checkNotNull(edges.version(start + index).writer).event
    }
}

/** A group has identical layout or diagnosis, but each access has its own evidence. */
internal class ObservationGroup<T>(val size: Int, val at: (Int) -> T)

internal class ObservationRows<T>(val groups: List<ObservationGroup<T>>) : AbstractCollection<T>() {
    override val size = groups.sumOf { it.size }

    fun examples() = groups.asSequence().map { it.at(0) }

    override fun iterator() = iterator {
        for (group in groups) {
            for (index in 0 until group.size) {
                if (index % 1024 == 0) ProgressManager.checkCanceled()
                yield(group.at(index))
            }
        }
    }
}
