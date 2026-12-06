package slanglsp.server.protocol

import com.intellij.openapi.editor.Document
import org.eclipse.lsp4j.Position

/** Converts UTF-16 positions, clamping to the line or document boundary. */
internal fun Document.protocolOffset(position: Position): Int =
    clampedOffset(position, lineCount, textLength, ::getLineStartOffset, ::getLineEndOffset)

/** Navigation rejects invalid lines and negative columns, but accepts positions past the end of a valid line. */
internal fun Document.navigationOffset(position: Position): Int? =
    if (position.line in 0..<lineCount && position.character >= 0) protocolOffset(position) else null

/** Line boundaries for a standalone LSP text snapshot. No editor read action is needed. */
internal class ProtocolTextLines(private val source: CharSequence) {
    private val starts = buildList {
        add(0)
        source.forEachIndexed { index, char ->
            if (char == '\n' || char == '\r' && source.getOrNull(index + 1) != '\n') {
                add(index + 1)
            }
        }
    }

    /** The offset must be in the snapshot and cannot divide a CRLF separator. */
    fun position(offset: Int): Position? {
        if (offset !in 0..source.length) return null

        val found = starts.binarySearch(offset)
        val line = if (found >= 0) found else -found - 2
        return if (offset <= lineEnd(line)) Position(line, offset - starts[line]) else null
    }

    fun offset(position: Position): Int =
        clampedOffset(position, starts.size, source.length, starts::get, ::lineEnd)

    /** Formatting positions must refer to an existing line and a column within its text. */
    fun offsetOrNull(position: Position): Int? {
        val start = starts.getOrNull(position.line) ?: return null
        val column = position.character
        return if (column in 0..(lineEnd(position.line) - start)) start + column else null
    }

    private fun lineEnd(line: Int): Int {
        val separatorEnd = starts.getOrNull(line + 1) ?: return source.length
        val separatorStart = separatorEnd - 1
        return if (source[separatorStart] == '\n' && source.getOrNull(separatorStart - 1) == '\r') {
            separatorStart - 1
        } else {
            separatorStart
        }
    }
}

private inline fun clampedOffset(
    position: Position,
    lineCount: Int,
    textLength: Int,
    lineStart: (Int) -> Int,
    lineEnd: (Int) -> Int,
): Int {
    val line = position.line
    if (line < 0) {
        return 0
    }
    if (line >= lineCount) {
        return textLength
    }

    val start = lineStart(line)
    val end = lineEnd(line)
    return start + position.character.coerceIn(0, end - start)
}
