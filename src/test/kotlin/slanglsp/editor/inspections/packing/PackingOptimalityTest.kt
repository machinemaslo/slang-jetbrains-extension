package slanglsp.editor.inspections.packing

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class PackingOptimalityTest {
    @Test
    fun comparesEveryFiveFieldInputAndEveryOrderingAgainstAnExhaustiveOracle() {
        val alphabet = listOf("float", "float3", "half3", "double")
        for (code in 0 until 1024) {
            val types = List(5) { alphabet[(code shr (it * 2)) and 3] }
            val sizes = BufferLayout.entries.associateWith { layout ->
                types.map { checkNotNull(layout.numeric(it, false)) }
            }
            checkOptimal(sizes, types.indices.toList())
        }
    }

    @Test
    fun checksMixedArraysMatricesAndPaddingRemoval() {
        val random = Random(95234)
        val alphabet = listOf("bool", "float3", "double2", "uint8_t", "half3", "float2x3", "float", "uint16_t")
        repeat(64) { trial ->
            val types = List(7) { alphabet.random(random) to random.nextInt(1, 4) }
            val sizes = BufferLayout.entries.shuffled(random).take(random.nextInt(2, 6)).associateWith { layout ->
                types.map { (name, count) ->
                    val field = checkNotNull(layout.numeric(name, trial % 2 == 0))
                    if (count == 1) field else checkNotNull(layout.array(field, count))
                }
            }
            checkOptimal(sizes, types.indices.filter { it != trial % 14 })
        }
    }

    private fun checkOptimal(sizes: Map<BufferLayout, List<Extent>>, payload: List<Int>) {
        val before = sizes.mapValues { (layout, fields) -> layout.record(fields).stride }
        var best = 0L
        var portable = 0L
        val order = payload.toMutableList()
        fun enumerate(index: Int) {
            if (index == order.size) {
                var saving = 0L
                var all = true
                for ((layout, fields) in sizes) {
                    val delta = before.getValue(layout) - layout.record(order.map(fields::get)).stride
                    if (delta < 0) return
                    if (delta == 0L) all = false
                    saving += delta
                }
                best = maxOf(best, saving)
                if (all) portable = maxOf(portable, saving)
                return
            }
            for (i in index until order.size) {
                java.util.Collections.swap(order, index, i)
                enumerate(index + 1)
                java.util.Collections.swap(order, index, i)
            }
        }
        enumerate(0)
        for (strict in listOf(false, true)) {
            val result = StructPacking.optimize(sizes, payload, strict)
            assertEquals(payload, result.indices.sorted())
            val expected = if (strict) portable else best
            assertEquals(expected, result.savings.sumOf { it.before - it.after }) { "strict=$strict $sizes $payload" }
            if (result.savings.isEmpty()) continue
            for ((layout, fields) in sizes) {
                val actual = layout.record(result.indices.map(fields::get)).stride
                val original = before.getValue(layout)
                assertTrue(actual <= original && (!strict || actual < original))
                assertEquals(actual, result.savings.singleOrNull { it.layout == layout }?.after ?: original)
            }
        }
    }
}
