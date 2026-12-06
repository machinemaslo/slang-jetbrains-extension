package slanglsp.analysis

import com.intellij.openapi.editor.EditorFactory
import com.intellij.testFramework.TestApplicationManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class CodePointLocationsTest {
    @Test
    fun convertsUnicodeColumnsAndSeparatesClampingFromStrictBounds() {
        TestApplicationManager.getInstance()
        val short = "a🧪b"
        val long = "x".repeat(132) + "📌🧪end"
        val text = "$short\n$long\n"
        val document = EditorFactory.getInstance().createDocument(text)
        val locations = CodePointLocations(document, text)
        val secondLine = short.length + 1

        assertEquals(3, locations.strictOffset(1, 3))
        assertEquals(short.length, locations.clampedOffset(1, 4))
        assertNull(locations.strictOffset(1, 4))
        assertEquals(secondLine + 134, locations.strictOffset(2, 134))
        assertEquals(secondLine + 136, locations.strictOffset(2, 135))
        assertEquals(secondLine + long.length, locations.clampedOffset(2, Int.MAX_VALUE))
        assertNull(locations.strictOffset(2, 138))
        assertEquals(text.length, locations.clampedOffset(3, 5))
        assertNull(locations.strictOffset(3, 1))
        assertEquals(0, locations.clampedOffset(Int.MIN_VALUE, Int.MIN_VALUE))
        assertNull(locations.strictOffset(Int.MIN_VALUE, 1))
        assertEquals(text.length, locations.clampedOffset(Int.MAX_VALUE, 1))
    }
}
