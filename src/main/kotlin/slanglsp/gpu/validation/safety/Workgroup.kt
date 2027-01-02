package slanglsp.gpu.validation.safety

import com.intellij.openapi.progress.ProgressManager
import slanglsp.SlangBundle.message

internal data class GroupSize(val x: Int, val y: Int, val z: Int) {
    val count: Long get() = x.toLong() * y * z
}

internal enum class Hazard { BOUNDS, DIVISION, SHIFT, BARRIER, RACE, DERIVATIVE }

internal data class Finding(
    val offset: Int, val kind: Hazard, val details: String,
    val sourceLine: Int? = null, val sourcePath: String? = null,
)

/** Missing information terminates this proof, never the compiler request. */
internal class UnsupportedFlow : RuntimeException(null, null, false, false)

internal fun supported(condition: Boolean) {
    if (!condition) throw UnsupportedFlow()
}

internal class AnalysisBudget {
    private val start = System.nanoTime()
    private var remaining = 131072

    fun step() {
        if (--remaining and 127 == 0) {
            ProgressManager.checkCanceled()
            supported(remaining >= 0 && System.nanoTime() - start < 100_000_000L)
        }
    }
}

/** Concrete witnesses for a single full group. No global buffer capacities or dispatch sizes are assumed. */
internal class Workgroup(private val size: Int) {
    private class InvalidOperation : RuntimeException(null, null, false, false)
    private data class Address(val allocation: String, val index: Long, val epoch: Int)
    private class Access(val lane: Int, val offset: Int)
    private class Cell {
        var reader: Access? = null
        var writer: Access? = null
    }

    private val memory = hashMapOf<Address, Cell>()
    private val faults = linkedMapOf<Pair<Int, Hazard>, MutableList<Int>>()
    private val lengths = hashMapOf<Int, Int>()
    private val conflicts = linkedMapOf<Int, Pair<Int, Int>>()
    private val barriers = ArrayList<MutableMap<Int, Int>>()
    private var epoch = 0
    private var sequence = 0
    private var lane = 0
    private var firstFault = Int.MAX_VALUE

    init {
        supported(size in 1..1024)
    }

    fun evaluate(body: (Int) -> Unit) {
        for (index in 0 until size) {
            lane = index
            epoch = 0
            sequence = 0
            try {
                body(index)
            } catch (_: InvalidOperation) {
                // No subsequent operation on this path has a defined witness.
                continue
            }
        }
    }

    fun fault(offset: Int, kind: Hazard): Nothing {
        firstFault = minOf(firstFault, sequence)
        faults.getOrPut(offset to kind) { mutableListOf() }.add(lane)
        throw InvalidOperation()
    }

    fun barrier(offset: Int, ordersShared: Boolean) {
        if (sequence == barriers.size) barriers.add(mutableMapOf())
        val reached = barriers[sequence++]
        reached[offset] = (reached[offset] ?: 0) + 1
        if (ordersShared) epoch++
    }

    fun access(allocation: String, length: Int, index: Long, offset: Int, write: Boolean, shared: Boolean) {
        if (index !in 0L until length.toLong()) {
            lengths[offset] = length
            fault(offset, Hazard.BOUNDS)
        }
        if (!shared) return
        val cell = memory.getOrPut(Address(allocation, index, epoch)) { Cell() }
        val previous = cell.writer ?: if (write) cell.reader else null
        if (previous != null && previous.lane != lane) {
            val site = if (previous.offset == offset) offset else maxOf(previous.offset, offset)
            conflicts.putIfAbsent(site, previous.lane to lane)
        }
        if (write && cell.writer == null) cell.writer = Access(lane, offset)
        if (!write && cell.reader == null) cell.reader = Access(lane, offset)
    }

    fun findings(): List<Finding> = buildList {
        val divergent = barriers.take(firstFault).firstOrNull { it.size != 1 || it.values.single() != this@Workgroup.size }
        if (divergent != null) {
            supported(divergent.size <= 64)
            for ((offset, count) in divergent) {
                add(Finding(offset, Hazard.BARRIER, message("safety.barrier", count, this@Workgroup.size)))
            }
            return@buildList
        }
        for ((key, lanes) in faults) {
            val (offset, kind) = key
            val witnesses = ranges(lanes)
            val details = when (kind) {
                Hazard.BOUNDS -> message("safety.bounds", lengths.getValue(offset), witnesses)
                Hazard.DIVISION -> message("safety.division", witnesses)
                Hazard.SHIFT -> message("safety.shift", witnesses)
                else -> throw UnsupportedFlow()
            }
            add(Finding(offset, kind, details))
        }
        if (faults.isEmpty()) {
            for ((offset, pair) in conflicts) {
                add(Finding(offset, Hazard.RACE, message("safety.race", pair.first, pair.second)))
            }
        }
        supported(this.size <= 64)
    }

    private fun ranges(lanes: List<Int>): String {
        val result = mutableListOf<String>()
        var i = 0
        while (i < lanes.size) {
            val first = lanes[i]
            while (i < lanes.lastIndex && lanes[i + 1] == lanes[i] + 1) i++
            val last = lanes[i++]
            result.add(if (first == last) "$first" else "$first–$last")
        }
        return result.joinToString(limit = 8)
    }
}
