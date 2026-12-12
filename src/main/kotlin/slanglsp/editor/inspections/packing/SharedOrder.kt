package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager

/** Search orders shared by all layouts. A prefix is dominated only when another ordering
 * of the same fields ends no later in *every* layout. All placement functions are monotone. */
internal object SharedOrder {
    private class State(val ends: LongArray, val previous: State?, val member: Int)

    fun improve(
        payload: List<Int>,
        sizes: Map<BufferLayout, List<Extent>>,
        original: Map<BufferLayout, RecordLayout>,
        strict: Boolean,
        nested: Boolean,
        saved: Long,
    ): List<Int>? {
        if (payload.size !in 2..4095 || sizes.size == 1 && payload.size <= 12) return null
        val layouts = sizes.keys.toList()
        val fields = sizes.values.toList()
        val alignment = IntArray(layouts.size) { i ->
            layouts[i].aggregateAlignment(payload.maxOf { fields[i][it].alignment })
        }
        val limits = LongArray(layouts.size) { original.getValue(layouts[it]).stride - if (strict) 1 else 0 }
        val endsLimit = LongArray(layouts.size) { original.getValue(layouts[it]).extent.size }
        val remaining = LongArray(layouts.size) { i -> payload.sumOf { fields[i][it].size } }
        val floor = layouts.indices.sumOf { align(remaining[it], alignment[it]) }
        var best = original.values.sumOf { it.stride } - saved
        if (best <= floor) return null

        // A state is a mixed-radix count of fields consumed from each signature. For example
        // 10 float3 and 10 float fields require 11*11 states rather than 2^20. Equal fields
        // stay in source order since exchanging them cannot affect any stride.
        val groups = payload.groupBy { index -> fields.map { it[index] } }.values.toList()
        if (groups.size == 1 || groups.size > 12) return null
        val step = IntArray(groups.size)
        var count = 1
        for (i in groups.indices) {
            step[i] = count
            count *= groups[i].size + 1
            if (count > 4096) return null
        }
        val consumed = IntArray(groups.size)
        val frontier = arrayOfNulls<MutableList<State>>(count)
        frontier[0] = mutableListOf(State(LongArray(layouts.size), null, -1))
        var winner: State? = null
        var transitions = 0
        val rest = remaining.copyOf()
        val ends = LongArray(layouts.size)
        search@ for (mask in 0 until frontier.lastIndex) {
            val states = frontier[mask] ?: continue
            ProgressManager.checkCanceled()
            remaining.copyInto(rest)
            for (i in groups.indices) {
                consumed[i] = (mask / step[i]) % (groups[i].size + 1)
                if (consumed[i] == 0) continue
                for (j in layouts.indices) rest[j] -= fields[j][groups[i].first()].size * consumed[i]
            }
            for (i in groups.indices) {
                val member = groups[i].getOrNull(consumed[i]) ?: continue
                val next = mask + step[i]
                candidate@ for (state in states) {
                    // Bound pathological trade-offs on the editor thread. Even without pruning
                    // eight members have only 109,600 non-empty ordered prefixes.
                    if (++transitions > 150_000) break@search
                    var lower = 0L
                    for (j in layouts.indices) {
                        val field = fields[j][member]
                        val start = layouts[j].start(state.ends[j], field)
                        val minimumEnd = start + rest[j]
                        if (nested && minimumEnd > endsLimit[j]) continue@candidate
                        val bound = align(minimumEnd, alignment[j])
                        if (bound > limits[j]) continue@candidate
                        lower += bound
                        ends[j] = start + field.size
                    }
                    if (lower >= best) continue
                    if (next == frontier.lastIndex) {
                        best = lower
                        winner = State(ends.copyOf(), state, member)
                        if (best == floor) break@search
                        continue
                    }
                    val peers = frontier[next] ?: mutableListOf<State>().also { frontier[next] = it }
                    if (peers.any { peer -> ends.indices.all { peer.ends[it] <= ends[it] } }) continue
                    peers.removeAll { peer -> ends.indices.all { ends[it] <= peer.ends[it] } }
                    peers.add(State(ends.copyOf(), state, member))
                }
            }
            frontier[mask] = null
        }
        return winner?.let { last ->
            generateSequence(last) { it.previous }.take(payload.size).map { it.member }.toList().asReversed()
        }
    }
}
