package slanglsp.editor.completion

import com.intellij.codeInsight.completion.PlainPrefixMatcher
import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.openapi.progress.ProgressManager
import java.util.BitSet

internal class ExportNameQuery(private val matcher: PrefixMatcher, private val visible: Set<String>) {
    private val ascii = matcher.prefix.all { it.code < 128 }
    private val plain = matcher.javaClass === PlainPrefixMatcher::class.java
    private var lastName: String? = null
    private var lastAccepted = false
    val startOnly = matcher.prefix.takeIf {
        if (it.isEmpty() || !ascii || !plain) {
            false
        } else {
            // For a plain matcher this candidate contains the prefix but cannot start with it.
            val leading = if (it.startsWith('!')) '_' else '!'
            !matcher.prefixMatches("$leading$it")
        }
    }

    // Typo-tolerant and custom matchers need not contain the input letters. Non-ASCII input can
    // also be converted by the IDE's keyboard-layout matcher.
    val required = if (ascii && plain && startOnly == null) exportNameMask(matcher.prefix) else 0L

    fun accepts(name: String): Boolean = name !in visible && matcher.prefixMatches(name)

    // Catalogs group exports by name, and overloads in source are often adjacent.
    // One entry handles those repetitions without building a map on each keystroke.
    fun acceptsRepeated(name: String): Boolean {
        if (lastName != name) {
            lastAccepted = accepts(name)
            lastName = name
        }
        return lastAccepted
    }

    fun passesMask(name: String): Boolean = required == 0L || exportNameMask(name) and required == required
}

/** Owns a sorted list of ASCII export names and compact postings for fuzzy candidate selection. */
internal class ExportNameCatalog<T>(
    entries: ArrayList<T>,
    private val nameOf: (T) -> String,
) {
    val entries: List<T> = entries.apply { sortWith(compareBy(String.CASE_INSENSITIVE_ORDER, nameOf)) }
    private val byCharacter = arrayOfNulls<BitSet>(NAME_CHARACTERS)

    init {
        for (index in entries.indices) {
            if (index and 63 == 0) ProgressManager.checkCanceled()

            @Suppress("CanBeVal") // Each iteration clears one bit from the remaining mask.
            var letters = exportNameMask(nameOf(entries[index]))
            while (letters != 0L) {
                val letter = letters.countTrailingZeroBits()
                val positions = byCharacter[letter] ?: BitSet(entries.size).also { byCharacter[letter] = it }
                positions.set(index)
                letters = letters and (letters - 1)
            }
        }
    }

    fun forEachCandidate(query: ExportNameQuery, consume: (T) -> Unit) {
        val prefix = query.startOnly
        if (prefix != null) {
            for (index in lowerBound(prefix) until entries.size) {
                ProgressManager.checkCanceled()
                val entry = entries[index]
                if (!nameOf(entry).startsWith(prefix, ignoreCase = true)) break
                consume(entry)
            }
            return
        }

        if (query.required == 0L) {
            for (index in entries.indices) {
                if (index and 63 == 0) ProgressManager.checkCanceled()
                consume(entries[index])
            }
            return
        }

        val positions = matchingPositions(query.required) ?: return
        var index = positions.nextSetBit(0)
        while (index >= 0) {
            ProgressManager.checkCanceled()
            consume(entries[index])
            index = positions.nextSetBit(index + 1)
        }
    }

    private fun lowerBound(prefix: String): Int {
        var low = 0
        var high = entries.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (String.CASE_INSENSITIVE_ORDER.compare(nameOf(entries[middle]), prefix) < 0) {
                low = middle + 1
            } else {
                high = middle
            }
        }
        return low
    }

    private fun matchingPositions(required: Long): BitSet? {
        val first = byCharacter[required.countTrailingZeroBits()] ?: return null
        var remaining = required and (required - 1)
        if (remaining == 0L) return first

        val matches = first.clone() as BitSet
        while (remaining != 0L) {
            matches.and(byCharacter[remaining.countTrailingZeroBits()] ?: return null)
            if (matches.isEmpty) return null
            remaining = remaining and (remaining - 1)
        }
        return matches
    }
}

/** Each posting uses at most one bit per name, plus fixed backing-array and object overhead. */
internal const val EXPORT_CATALOG_OVERHEAD_BYTES = 2048L
private const val NAME_CHARACTERS = 37

private fun exportNameMask(name: String): Long =
    name.fold(0L) { mask, character ->
        val index = when (character) {
            in 'a'..'z' -> character - 'a'
            in 'A'..'Z' -> character - 'A'
            in '0'..'9' -> character - '0' + 26
            '_' -> 36
            else -> return@fold mask
        }
        mask or (1L shl index)
    }
