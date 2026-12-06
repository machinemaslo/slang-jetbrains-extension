package slanglsp.reflection

import java.nio.charset.CharacterCodingException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.sha256
import slanglsp.analysis.utf8Sha256

internal class ReflectionCacheTest {
    @Test
    fun hashesLargeEditorTextInBoundedChunks() {
        val text = "a".repeat(16 * 1024 - 1) + "🧪é\r\n".repeat(9000)
        val sequence = object : CharSequence {
            override val length: Int get() = text.length
            override fun get(index: Int): Char = text[index]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)
            override fun toString(): String = error("Large editor snapshots must not be copied to a String")
        }
        var checks = 0
        assertArrayEquals(sha256(text.toByteArray()), utf8Sha256(sequence) { checks++ })
        assertTrue(checks > 3)
        assertThrows(CharacterCodingException::class.java) {
            utf8Sha256("$text\uD800") {}
        }

        for (malformed in listOf("\uD800x", "a".repeat(8191) + "\uD800x", "$text\uD800")) {
            assertArrayEquals(sha256(malformed.toByteArray()), utf8Sha256(malformed, rejectMalformed = false) {})
        }
    }

    @Test
    fun sharesTheBudgetAcrossValuesAndEvictsLeastRecentlyUsed() {
        val cache = WeightedCache<String, Any>(10)
        cache.put("index", "index", 5)
        cache.put("shader", 1, 4)
        assertEquals("index", cache["index"])

        cache.put("reverse", 2, 5)
        assertNull(cache["shader"])
        assertEquals("index", cache["index"])
        assertEquals(2, cache["reverse"])

        cache.put("oversized", 3, 11)
        assertNull(cache["oversized"])
        assertEquals("index", cache["index"])
        assertEquals(2, cache["reverse"])

        cache.put("index", "updated", 4)
        cache.put("shader", 4, 1)
        assertEquals("updated", cache["index"])
        assertEquals(4, cache["shader"])
        assertEquals(2, cache["reverse"])
    }

    @Test
    fun chargesSharedDataUntilItsLastOwnerIsRemoved() {
        val cache = WeightedCache<String, String>(12)
        val inputs = WeightedCache.SharedWeight(6)
        for (key in listOf("index", "first shader", "second shader")) {
            cache.put(key, key, 2, inputs)
            assertEquals(key, cache[key])
        }

        assertEquals("index", cache["index"])
        assertEquals("first shader", cache["first shader"])
        assertEquals("second shader", cache["second shader"])
        cache.put("reverse", "reverse", 2)
        assertNull(cache["index"])
        assertEquals("first shader", cache["first shader"])
        assertEquals("second shader", cache["second shader"])

        cache.remove("first shader")
        cache.removeKeysMatching { it == "second shader" }
        cache.put("other build", "other build", 10)
        assertEquals("reverse", cache["reverse"])
        assertEquals("other build", cache["other build"])
    }
}
