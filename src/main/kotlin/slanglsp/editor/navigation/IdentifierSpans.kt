package slanglsp.editor.navigation

import com.intellij.openapi.progress.ProgressManager
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.LongArrayList
import java.util.Arrays

/** Hash-ordered primitive spans. Equal hashes keep source order and are checked against the text. */
internal class IdentifierSpans private constructor(private val keys: LongArray, private val offsets: IntArray) {
    val bytes: Long get() = 192L + Long.SIZE_BYTES * keys.size + Int.SIZE_BYTES * offsets.size

    fun forEachMatch(text: CharSequence, name: String, consume: (start: Int) -> Unit) {
        val hash = name.hashCode().toLong() shl Int.SIZE_BITS
        val first = Arrays.binarySearch(keys, hash)
        var index = if (first < 0) -first - 1 else first

        while (index < keys.size && keys[index] and HASH_MASK == hash) {
            ProgressManager.checkCanceled()
            val span = keys[index++].toInt() * 2
            val start = offsets[span]
            if (offsets[span + 1] - start == name.length && text.regionMatches(start, name, 0, name.length)) {
                consume(start)
            }
        }
    }

    class Builder(private val text: CharSequence) {
        private val keys = LongArrayList()
        private val offsets = IntArrayList()
        val size: Int get() = keys.size

        fun add(start: Int, end: Int) {
            var hash = 0
            for (offset in start..<end) {
                hash = 31 * hash + text[offset].code
            }
            keys.add((hash.toLong() shl Int.SIZE_BITS) or size.toLong())
            offsets.add(start)
            offsets.add(end)
        }

        fun build(): IdentifierSpans = IdentifierSpans(keys.toLongArray().apply { sort() }, offsets.toIntArray())
    }
}

private const val HASH_MASK = -0x1_0000_0000L
