package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import it.unimi.dsi.fastutil.ints.IntArrayList
import java.util.BitSet
import slanglsp.gpu.validation.buffers.BufferComparisons
import slanglsp.gpu.validation.buffers.BufferConflict
import slanglsp.gpu.validation.descriptors.PipelineDescriptors
import slanglsp.gpu.validation.interfaces.StageInterfaces
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.PushBlock
import slanglsp.renderdoc.ResourceAccess

/** Position in the immutable frame plus the original access ordinal, including duplicate bindings. */
internal class RecordedSites(private val events: List<FrameEvent>) {
    private var positions = IntArray(4)
    var size = 0
        private set
    var distinctEvents = true
        private set

    fun append(position: Int, ordinal: Int) {
        if (size > 0 && positions[2 * size - 2] == position) {
            if (positions[2 * size - 1] == ordinal) return
            distinctEvents = false
        }
        if (2 * size == positions.size) positions = positions.copyOf(positions.size * 2)
        positions[2 * size] = position
        positions[2 * size + 1] = ordinal
        size++
    }

    fun event(index: Int) = events[positions[2 * index]].id
    fun ordinal(index: Int) = positions[2 * index + 1]
}

private const val RUN_BLOCK = 256

internal class RecordedPush(val block: PushBlock, val calls: RecordedSites)

internal class ShaderObservations(val order: Int) {
    var invocations: RecordedSites? = null
    val accesses = linkedMapOf<ResourceAccess, RecordedSites>()
    val pushes = linkedMapOf<String, RecordedPush>()
    val outputs = arrayListOf<OutputObservation>()
    val blocks = IntArrayList()

    fun recordRun(start: Int) {
        val block = start / RUN_BLOCK
        if (blocks.isEmpty || blocks.getInt(blocks.size - 1) != block) blocks.add(block)
    }
}

/** Group by recorded shader, independently of which project files currently resolve. */
internal class RecordedObservations(history: CaptureHistory) {
    val stageInterfaces = StageInterfaces()
    val pipelineDescriptors = PipelineDescriptors()
    val bufferConflicts = hashMapOf<String, MutableList<BufferConflict>>()
    val shaders = linkedMapOf<String, ShaderObservations>()
    private val edges = history.connections
    private val boundaries = BitSet()

    /** A block can contain unrelated runs. Filter them before resolving any source data. */
    fun forEachRun(selected: Set<String>? = null, visit: (start: Int, count: Int) -> Unit) {
        val blocks = selected?.let {
            val result = BitSet()
            for (shader in it) {
                val ids = shaders[shader]?.blocks ?: continue
                for (i in ids.indices) result.set(ids.getInt(i))
            }
            result
        }
        var start = 0
        while (start < edges.size) {
            if (blocks != null && !blocks[start / RUN_BLOCK]) {
                val block = blocks.nextSetBit(start / RUN_BLOCK)
                if (block < 0) break
                start = boundaries.nextSetBit(block * RUN_BLOCK)
            }
            val end = boundaries.nextSetBit(start + 1)
            ProgressManager.checkCanceled()
            if (selected == null || edges.access(start).shader in selected ||
                checkNotNull(edges.version(start).writer).access.shader in selected
            ) visit(start, end - start)
            start = end
        }
    }

    init {
        val events = history.capture.analysis.events
        fun group(shader: String) = shaders.getOrPut(shader) { ShaderObservations(shaders.size) }
        val pending = PendingOutputs()
        val uses = EventUses(ignoreBarriers = true)
        if (!history.capture.degraded) {
            val vulkan = history.capture.header.api == "Vulkan"
            val stages = stageInterfaces.Builder(history.capture.analysis)
            val descriptors = pipelineDescriptors.Builder(history.capture.analysis)
            for ((position, event) in events.withIndex()) {
                if (position % 1024 == 0) ProgressManager.checkCanceled()
                if (vulkan && event.shaders.size >= 2) {
                    stages.record(event)
                    descriptors.record(event)
                }
                for (block in event.push) {
                    val pushes = group(block.shader).pushes
                    pushes.getOrPut(block.name) { RecordedPush(block, RecordedSites(events)) }.calls.append(position, -1)
                }
                for (shader in event.shaders) {
                    val owner = group(shader)
                    val calls = owner.invocations ?: RecordedSites(events).also { owner.invocations = it }
                    calls.append(position, -1)
                }
                for ((ordinal, access) in event.accesses.withIndex()) {
                    val eligible = access.mode == AccessMode.WRITE && access.evidence == "ColorTarget" &&
                        access.shader.isNotBlank() && history.byResource[access.resource]?.kind == "Texture" &&
                        !history.sharesAllocation(access.resource) && uses.sole(event, ordinal)
                    pending.visit(event.id, access, eligible, ordinal)
                    if (access.shader.isNotEmpty()) {
                        group(access.shader).accesses.getOrPut(access) { RecordedSites(events) }.append(position, ordinal)
                    }
                }
            }
        }
        for (output in pending.finish()) group(output.access.shader).outputs.add(output)
        val buffers = BufferComparisons(history)
        // Runs share binding identities and confidence. Writers are either fixed or strictly increasing.
        for (i in edges.indices) {
            if (i % 4096 == 0) ProgressManager.checkCanceled()
            buffers.conflict(i)?.let { conflict ->
                bufferConflicts.getOrPut(edges.access(i).shader) { arrayListOf() }.add(conflict)
            }
            if (i > 0 && edges.exact(i) == edges.exact(i - 1) &&
                edges.event(i).id > edges.event(i - 1).id &&
                edges.access(i) == edges.access(i - 1)
            ) {
                val version = edges.version(i)
                val previous = edges.version(i - 1)
                val writer = checkNotNull(version.writer)
                val prior = checkNotNull(previous.writer)
                val start = boundaries.length() - 1
                val first = checkNotNull(edges.version(start).writer)
                val consistent = first.event == prior.event && writer.event == prior.event ||
                    writer.event > prior.event && (first.event < prior.event || i == start + 1)
                if (consistent && writer.access == prior.access && version.resource == previous.resource &&
                    (version.transfer == null) == (previous.transfer == null)
                ) continue
            }
            boundaries.set(i)
            group(edges.access(i).shader).recordRun(i)
            group(checkNotNull(edges.version(i).writer).access.shader).recordRun(i)
        }
        if (edges.isNotEmpty()) boundaries.set(edges.size)
    }
}
