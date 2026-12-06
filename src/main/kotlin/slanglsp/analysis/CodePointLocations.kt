package slanglsp.analysis

import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList

/** Converts one-based compiler positions against one editor snapshot. */
internal class CodePointLocations(private val document: Document, private val text: CharSequence) {
    private val longLines = Int2ObjectOpenHashMap<IntArray>()

    fun clampedOffset(line: Int, column: Int): Int {
        val index = line.coerceAtLeast(1) - 1
        if (index >= document.lineCount) return text.length
        return offset(index, column.coerceAtLeast(1) - 1)
    }

    fun strictOffset(line: Int, column: Int): Int? {
        if (line !in 1..document.lineCount || column < 1) return null
        val index = line - 1
        return offset(index, column - 1).takeIf { it < document.getLineEndOffset(index) }
    }

    private fun offset(line: Int, distance: Int): Int {
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        if (distance == 0) return start
        if (distance >= end - start) return end

        if (end - start <= 128) {
            var offset = start
            repeat(distance) {
                if (offset >= end) return end
                offset += if (isSurrogatePair(offset, end)) 2 else 1
            }
            return offset
        }

        // Only surrogate pairs change the relationship between the two column systems.
        val pairs = longLines.get(line) ?: surrogateColumns(start, end).also { longLines.put(line, it) }
        val found = pairs.binarySearch(distance)
        val skipped = if (found >= 0) found else -found - 1
        return start + minOf(distance, end - start - skipped) + skipped
    }

    private fun isSurrogatePair(offset: Int, end: Int): Boolean =
        text[offset].isHighSurrogate() && offset + 1 < end && text[offset + 1].isLowSurrogate()

    private fun surrogateColumns(start: Int, end: Int): IntArray {
        var pairs: IntArrayList? = null
        var offset = start
        var nextCheck = start
        while (offset < end) {
            if (offset >= nextCheck) {
                ProgressManager.checkCanceled()
                nextCheck = offset + minOf(1024, end - offset)
            }
            if (isSurrogatePair(offset, end)) {
                val columns = pairs ?: IntArrayList().also { pairs = it }
                columns.add(offset - start - columns.size)
                offset++
            }
            offset++
        }
        return pairs?.toIntArray() ?: noSurrogates
    }
}

private val noSurrogates = IntArray(0)
