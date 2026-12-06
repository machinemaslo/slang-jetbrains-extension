package slanglsp.server.protocol

import com.intellij.openapi.editor.impl.DocumentImpl
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class DocumentPositionsTest {
    @Test
    fun keepsUtf16OffsetsAndTheCallersBoundsPolicies() {
        val text = "🧪\nabc\n"
        val snapshot = ProtocolTextLines(text)
        val document = DocumentImpl(text)

        for ((position, offset) in listOf(
            Position(0, 2) to 2,
            Position(0, 50) to 2,
            Position(1, 1) to 4,
            Position(1, -1) to 3,
            Position(-1, 0) to 0,
            Position(50, 0) to text.length,
        )) {
            assertEquals(offset, snapshot.offset(position))
            assertEquals(offset, document.protocolOffset(position))
        }
        assertEquals(Position(1, 1), snapshot.position(4))
        assertEquals(2, document.navigationOffset(Position(0, 50)))
        assertNull(document.navigationOffset(Position(1, -1)))
        assertNull(document.navigationOffset(Position(-1, 0)))
        assertNull(document.navigationOffset(Position(50, 0)))
    }

    @Test
    fun snapshotTreatsCrLfLfAndCrAsLineSeparators() {
        val text = "🧪\r\n\nabc\r"
        val snapshot = ProtocolTextLines(text)

        for ((position, offset) in listOf(
            Position(0, 0) to 0,
            Position(0, 2) to 2,
            Position(1, 0) to 4,
            Position(2, 0) to 5,
            Position(2, 3) to 8,
            Position(3, 0) to text.length,
        )) {
            assertEquals(offset, snapshot.offsetOrNull(position))
            assertEquals(position, snapshot.position(offset))
        }

        assertEquals(2, snapshot.offset(Position(0, 50)))
        assertEquals(4, snapshot.offset(Position(1, 50)))
        assertNull(snapshot.offsetOrNull(Position(0, 3)))
        assertNull(snapshot.offsetOrNull(Position(1, 1)))
        assertNull(snapshot.offsetOrNull(Position(3, -1)))
        assertNull(snapshot.offsetOrNull(Position(4, 0)))
        assertNull(snapshot.position(-1))
        assertNull(snapshot.position(3))
        assertNull(snapshot.position(text.length + 1))
    }
}
