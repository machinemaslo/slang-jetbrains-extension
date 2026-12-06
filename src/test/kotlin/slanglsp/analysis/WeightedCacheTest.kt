package slanglsp.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class WeightedCacheTest {
    @Test
    fun evictingAnOwnersLastEntryKeepsItsChargeIfTheIncomingEntrySharesIt() {
        val cache = WeightedCache<String, String>(15)
        val first = WeightedCache.SharedWeight(5)
        val second = WeightedCache.SharedWeight(4)
        val third = WeightedCache.SharedWeight(3)

        cache.put("old", "old", 2, setOf(first, second))
        cache.put("overlap", "overlap", 1, second)
        cache.put("independent", "independent", 2)
        cache.put("next", "next", 2, setOf(first, third))

        assertNull(cache["old"])
        assertNull(cache["overlap"])
        cache.put("fits", "fits", 3)
        assertEquals("independent", cache["independent"])
        assertEquals("next", cache["next"])
        assertEquals("fits", cache["fits"])
    }

    @Test
    fun replacementsAndTheEntryLimitReleaseOnlyTheOwnersThatLeave() {
        val cache = WeightedCache<String, String>(13, maxEntries = 2)
        val first = WeightedCache.SharedWeight(4)
        val second = WeightedCache.SharedWeight(4)

        cache.put("a", "a", 2, setOf(first, second))
        cache.put("b", "b", 2, first)
        cache.put("a", "updated", 2, setOf(first, second))
        assertEquals("updated", cache["a"])

        cache.put("c", "c", 1, first)
        assertNull(cache["b"])
        assertEquals("updated", cache["a"])
        cache.removeKeysMatching { it == "a" }

        cache.put("fits", "fits", 8)
        assertEquals("c", cache["c"])
        assertEquals("fits", cache["fits"])

        cache.clear()
        cache.put("full", "full", 13)
        assertEquals("full", cache["full"])
    }

    @Test
    fun anOversizedReplacementRemovesTheOldValueWithoutEvictingNeighbors() {
        val cache = WeightedCache<String, Int>(Long.MAX_VALUE)
        val shared = WeightedCache.SharedWeight(Long.MAX_VALUE - 2)
        cache.put("neighbor", 1, 1)
        cache.put("replaced", 2, 1, shared)

        cache.put("replaced", 3, 1, setOf(shared, WeightedCache.SharedWeight(2)))
        assertNull(cache["replaced"])
        assertEquals(1, cache["neighbor"])

        cache.put("fits", 4, Long.MAX_VALUE - 1)
        assertEquals(1, cache["neighbor"])
        assertEquals(4, cache["fits"])
    }
}
