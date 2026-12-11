package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange

internal object StructPacking {
    data class Saving(val layout: BufferLayout, val before: Long, val after: Long)
    data class Plan(
        val name: TextRange,
        val members: TextRange,
        val replacement: String,
        val savings: List<Saving>,
    )

    fun plans(source: String, unusedPadding: Set<Int>, file: PackingFile, types: PackingTypes): List<Plan> =
        file.records.mapNotNull { record ->
            ProgressManager.checkCanceled()
            val layouts = types.layouts(record.name.text)
            if (!record.movable || layouts.isEmpty()) return@mapNotNull null
            val fields = record.members
            val payload = fields.indices.filterNot { fields[it].offset in unusedPadding }
            if (payload.isEmpty()) return@mapNotNull null
            val sizes = layouts.associateWith { types.fields(record, it) ?: return@mapNotNull null }
            val original = sizes.mapValues { (layout, values) -> layout.record(values).stride }
            // Prefer deletion alone on ties. Compare the same physical order under every consumer's rules.
            val candidates = linkedSetOf(payload)
            for ((layout, values) in sizes) {
                candidates.add(compact(payload, values, layout))
            }
            var best = 0L
            var chosen = payload
            var savings = emptyList<Saving>()
            for (order in candidates) {
                val changes = sizes.map { (layout, values) ->
                    Saving(layout, original.getValue(layout), layout.record(order.map(values::get)).stride)
                }
                if (changes.any { it.after > it.before }) continue
                val saved = changes.sumOf { it.before - it.after }
                if (saved > best) {
                    best = saved
                    chosen = order
                    savings = changes.filter { it.after < it.before }
                }
            }
            if (best == 0L) return@mapNotNull null
            val start = fields.first().declaration.startOffset
            val end = fields.last().declaration.endOffset
            val separator = source.substring(record.body, start).ifEmpty { " " }
            val replacement = chosen.joinToString(separator) { fields[it].declaration.substring(source) }
            Plan(TextRange(record.name.start, record.name.end), TextRange(start, end), replacement, savings)
        }

    private fun compact(payload: List<Int>, fields: List<Extent>, layout: BufferLayout): List<Int> {
        val current = layout.record(payload.map(fields::get))
        val alignment = current.extent.alignment
        val minimum = align(payload.sumOf { fields[it].size }, alignment)
        if (current.stride == minimum) return payload

        // A queue per alignment keeps equal members stable and fills e.g. a float3's fourth lane first.
        val queues = payload.groupBy { fields[it].alignment }.toSortedMap(reverseOrder()).values.map { ArrayDeque(it) }
        var end = 0L
        val greedy = List(payload.size) {
            val queue = queues.minBy {
                if (it.isEmpty()) Long.MAX_VALUE else layout.start(end, fields[it.first()])
            }
            val index = queue.removeFirst()
            val field = fields[index]
            end = layout.start(end, field) + field.size
            index
        }
        if (align(end, alignment) == minimum || payload.size > 12) return greedy

        // For small, irregular records find the exact minimum. An earlier end dominates every later
        // end for the same subset because all placement rules are monotone in the current offset.
        val ends = LongArray(1 shl payload.size) { Long.MAX_VALUE }
        val last = IntArray(ends.size)
        ends[0] = 0
        for (mask in 1 until ends.size) {
            ProgressManager.checkCanceled()
            for (index in payload.indices) {
                val bit = 1 shl index
                if (mask and bit == 0) continue
                val field = fields[payload[index]]
                val next = layout.start(ends[mask xor bit], field) + field.size
                if (next < ends[mask]) {
                    ends[mask] = next
                    last[mask] = index
                }
            }
        }
        if (align(ends.last(), alignment) >= align(end, alignment)) return greedy
        var mask = ends.lastIndex
        return List(payload.size) {
            val index = last[mask]
            mask = mask xor (1 shl index)
            payload[index]
        }.asReversed()
    }
}
