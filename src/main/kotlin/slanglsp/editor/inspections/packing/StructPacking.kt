package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import slanglsp.analysis.WeightedCache

internal object StructPacking {
    data class Saving(val layout: BufferLayout, val before: Long, val after: Long)
    data class Plan(
        val name: TextRange,
        val members: TextRange,
        val replacement: String,
        val declarations: List<TextRange>,
        val separator: String,
        val savings: List<Saving>,
        val canRepack: Boolean,
        val hint: Boolean = false,
    )

    private data class Problem(
        val sizes: Map<BufferLayout, List<Extent>>,
        val payload: List<Int>,
        val strict: Boolean,
        val nested: Boolean,
    )

    internal data class Order(val indices: List<Int>, val savings: List<Saving>)

    /** Cache only physical shapes, never source offsets, replacement text or permission to edit. */
    class Orders {
        private val entries = WeightedCache<Problem, Order>(4L * 1024 * 1024, 2048)

        fun get(sizes: Map<BufferLayout, List<Extent>>, payload: List<Int>, strict: Boolean, nested: Boolean): Order {
            val key = Problem(sizes, payload, strict, nested)
            return entries[key] ?: optimize(sizes, payload, strict, nested).also {
                entries.put(key, it, 512L + sizes.values.sumOf { fields -> fields.size * 96L })
            }
        }
    }

    fun plans(
        source: String,
        unusedPadding: Set<Int>,
        file: PackingFile,
        types: PackingTypes,
        hints: Boolean = false,
        orders: Orders? = null,
    ): List<Plan> =
        file.records.mapNotNull { record ->
            ProgressManager.checkCanceled()
            val name = types.key(record)
            val layouts = types.layouts(name)
            if (!record.movable || layouts.isEmpty()) return@mapNotNull null
            val fields = record.members
            val payload = fields.indices.filterNot { fields[it].offset in unusedPadding }
            if (payload.isEmpty()) return@mapNotNull null
            val sizes = layouts.associateWith { types.fields(record, it) ?: return@mapNotNull null }
            val nested = types.isNested(name)
            fun solve(strict: Boolean) =
                orders?.get(sizes, payload, strict, nested) ?: optimize(sizes, payload, strict, nested)
            val strict = types.requiresSavingsInEveryLayout(name)
            val primary = solve(strict)
            val hint = primary.savings.isEmpty() && strict && hints
            val (chosen, savings) = if (hint) solve(false) else primary
            if (savings.isEmpty()) return@mapNotNull null
            val start = fields.first().declaration.startOffset
            val end = fields.last().declaration.endOffset
            val separator = source.substring(record.body, start).ifEmpty { " " }
            val declarations = chosen.map { fields[it].declaration }
            val replacement = declarations.joinToString(separator) { it.substring(source) }
            Plan(
                TextRange(record.name.start, record.name.end), TextRange(start, end),
                replacement, declarations, separator, savings,
                canRepack = !hint && !types.hasPositionalInitializer(name),
                hint = hint,
            )
        }

    internal fun optimize(
        sizes: Map<BufferLayout, List<Extent>>,
        payload: List<Int>,
        strict: Boolean,
        nested: Boolean = false,
    ): Order {
        val original = sizes.mapValues { (layout, values) -> layout.record(values) }
        val alignments = sizes.mapValues { (layout, values) -> layout.aggregateAlignment(payload.maxOf { values[it].alignment }) }
        val unchanged = Order(payload, emptyList())
        var maximum = 0L
        for ((layout, values) in sizes) {
            val alignment = alignments.getValue(layout)
            val floor = align(payload.sumOf { values[it].size }, alignment)
            val available = original.getValue(layout).stride - floor
            if (strict && available <= 0) return unchanged
            maximum += available
        }
        if (maximum == 0L) return unchanged
        var best = 0L
        var result = unchanged
        fun consider(order: List<Int>) {
            val changes = sizes.map { (layout, values) ->
                val before = original.getValue(layout)
                val end = layout.end(order, values)
                // Scalar and DX parents may place the next member inside the child's tail padding.
                if (nested && end > before.extent.size) return
                Saving(layout, before.stride, align(end, alignments.getValue(layout)))
            }
            if (changes.any { it.after > it.before || strict && it.after == it.before }) return
            val saved = changes.sumOf { it.before - it.after }
            if (saved > best) {
                best = saved
                result = Order(order, changes.filter { it.after < it.before })
            }
        }
        // Prefer deletion alone on ties. Stop as soon as the sum of aligned payloads is attained.
        if (payload.size < sizes.values.first().size) consider(payload)
        for ((layout, values) in sizes) {
            if (best == maximum) return result
            val order = compact(payload, values, layout)
            if (order != payload && order != result.indices) consider(order)
        }
        if (best < maximum) SharedOrder.improve(payload, sizes, original, strict, nested, best)?.let(::consider)
        return result
    }

    private fun compact(payload: List<Int>, fields: List<Extent>, layout: BufferLayout): List<Int> {
        val current = layout.record(payload.map(fields::get))
        val alignment = current.extent.alignment
        val minimum = align(payload.sumOf { fields[it].size }, alignment)
        if (current.stride == minimum) return payload

        // DX vectors often share alignment but have different register footprints. Prefer the
        // largest one that fits the current register, keeping equal-sized fields stable.
        val queues = payload.groupBy {
            val field = fields[it]
            if (layout == BufferLayout.DX) field.size.coerceAtMost(16).toInt() else field.alignment
        }.toSortedMap(reverseOrder()).values.map { ArrayDeque(it) }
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
        if (align(end, alignment) == minimum) return greedy
        if (payload.size > 12) {
            val seed = if (align(end, alignment) < current.stride) greedy else payload
            return improveWindows(seed, fields, layout)
        }
        return shortestOrder(greedy, fields, layout, 0, end, alignment)
    }

    // Each bounded window starts at the preceding end. A shorter end cannot push a later field
    // forward, and limiting the number of windows caps work even on generated records.
    private fun improveWindows(order: List<Int>, fields: List<Extent>, layout: BufferLayout): List<Int> {
        val result = order.toMutableList()
        var start = 0L
        for (i in 0 until minOf(order.size - 1, 128) step 4) {
            val window = result.subList(i, minOf(i + 8, order.size))
            var end = start
            var gap = false
            for (index in window) {
                val field = fields[index]
                val offset = layout.start(end, field)
                if (offset > end) gap = true
                end = offset + field.size
            }
            if (gap) {
                val improved = shortestOrder(window, fields, layout, start, end, 1)
                improved.forEachIndexed { slot, index -> window[slot] = index }
            }
            for (index in window.take(4)) {
                val field = fields[index]
                start = layout.start(start, field) + field.size
            }
        }
        return result
    }

    private fun shortestOrder(
        payload: List<Int>,
        fields: List<Extent>,
        layout: BufferLayout,
        start: Long,
        end: Long,
        alignment: Int,
    ): List<Int> {
        // For small, irregular records find the exact minimum. An earlier end dominates every later
        // end for the same subset because all placement rules are monotone in the current offset.
        val ends = LongArray(1 shl payload.size) { Long.MAX_VALUE }
        val last = IntArray(ends.size)
        ends[0] = start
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
        if (align(ends.last(), alignment) >= align(end, alignment)) return payload
        var mask = ends.lastIndex
        return List(payload.size) {
            val index = last[mask]
            mask = mask xor (1 shl index)
            payload[index]
        }.asReversed()
    }
}
