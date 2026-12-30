package slanglsp.gpu.validation.buffers

import com.intellij.openapi.progress.ProgressManager
import java.util.IdentityHashMap
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.runtime.CaptureHistory
import slanglsp.gpu.runtime.Observation
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.binding
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ResourceAccess

internal class BufferPair(
    val capture: String,
    val producer: Endpoint,
    val consumer: Endpoint,
    val write: Observation,
    val read: Observation,
    val range: Region,
    val difference: BufferDifference,
)

internal class BufferConflict(val index: Int, val range: Region, val difference: BufferDifference)

/** Temporary index for the existing frame walk. Retain one witness per incompatible access pair. */
internal class BufferComparisons(private val history: CaptureHistory) {
    private val records = IdentityHashMap<Binding, BufferRecord?>()
    private val reported = hashSetOf<Pair<ResourceAccess, ResourceAccess>>()

    private fun record(access: ResourceAccess): BufferRecord? {
        val binding = history.capture.analysis.shaders[access.shader]?.binding(access) ?: return null
        if (binding.stride <= 0 || access.stride > 0 && binding.stride != access.stride ||
            access.region.size <= 0 || access.region.size % binding.stride != 0L
        ) return null
        if (binding !in records) records[binding] = BufferRecord.create(binding)
        return records[binding]
    }

    fun conflict(index: Int): BufferConflict? {
        val edges = history.connections
        val ranges = edges.ranges(index)
        if (ranges.isEmpty() || !edges.exact(index)) return null
        val version = edges.version(index)
        if (version.transfer != null) return null
        val write = version.writer?.access ?: return null
        val read = edges.access(index)
        if (write.shader == read.shader || write.region.offset != read.region.offset) return null
        val pair = write to read
        if (pair in reported) return null
        val output = record(write) ?: return null
        val input = record(read) ?: return null
        for (range in ranges) {
            val difference = output.difference(input, range, read.region.offset) ?: continue
            reported.add(pair)
            return BufferConflict(index, range, difference)
        }
        return null
    }
}

internal fun RuntimeSnapshot.bufferPairs(path: String, text: CharSequence, visit: (BufferPair) -> Unit) {
    if (files[path]?.links.isNullOrEmpty()) return
    for ((capture, fragment) in fragments) {
        val local = fragment.files[path] ?: continue
        val versions = fragment.versions
        val conflicts = versions.history.observations.bufferConflicts
        if (conflicts.isEmpty()) continue
        var checked = false
        for (id in local.contributors) {
            for (conflict in conflicts[id].orEmpty()) {
                ProgressManager.checkCanceled()
                val edge = versions.connections[conflict.index]
                if (!edge.current || edge.confidence != Confidence.VERIFIED) continue
                val write = edge.version.writer ?: continue
                val read = edge.consumer
                val consumer = fragment.declarations[read.access]?.takeIf { it.path == path } ?: continue
                val producer = fragment.declarations[write.access] ?: continue
                if (!checked && !text.contentEquals(fragment.reviewSources[path])) break
                checked = true
                visit(BufferPair(capture, producer, consumer, write, read, conflict.range, conflict.difference))
            }
        }
    }
}
