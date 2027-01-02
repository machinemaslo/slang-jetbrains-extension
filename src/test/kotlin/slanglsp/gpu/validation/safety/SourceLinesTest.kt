package slanglsp.gpu.validation.safety

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
internal class SourceLinesTest {
    @Test
    fun convertsCodePointsToEditorOffsetsAcrossBlankLines() {
        val lines = SourceLines("😀x\n\nλ😀y\n")
        assertEquals(2, lines.offset(1, 2))
        assertEquals(8, lines.offset(3, 3))
        assertEquals(3, lines.line(8))
        assertEquals(5, lines.start(3))
        assertEquals(1, lines.line(0))
        assertEquals(2, lines.line(4))
        assertNull(lines.offset(1, 3))
        assertNull(lines.offset(2, 1))
        assertNull(lines.offset(4, 1))
        assertNull(lines.offset(0, 1))
        assertNull(lines.offset(1, 0))
        assertNull(lines.offset(Long.MAX_VALUE, 1))
        assertNull(lines.offset(1, Long.MAX_VALUE))
    }

    @Test
    fun resolvesLateRowsAndEarlierRowsInAnyOrder() {
        val lines = SourceLines("x\n".repeat(10000) + "end")
        assertEquals(20002, lines.offset(10001, 3))
        assertEquals(10001, lines.line(20000))
        assertEquals(2, lines.offset(2, 1))
        assertNull(lines.offset(10002, 1))
        assertNull(lines.offset(10001, 4))
    }
}
