package slanglsp.language

import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import it.unimi.dsi.fastutil.ints.IntArrayList

/** UTF-16 offsets in the editor snapshot, including the complete logical directive line. */
internal data class Directive(
    val name: String,
    val start: Int,
    val hash: Int,
    val keyword: Int,
    val operand: Int,
    val end: Int,
    val keywordLine: Int,
    val nextLine: Int,
)

/** Locate directives only. Their expressions, macro expansion and includes belong to slangc. */
internal object PreprocessorDirectives {
    data class Scan(val directives: List<Directive>, val complete: Boolean) {
        val completeDirectives: List<Directive>? get() = directives.takeIf { complete }
    }

    private val CACHE = Key.create<Slot>("slang.preprocessorDirectives")
    private val EMPTY = Scan(emptyList(), complete = true)

    private data class CachedScan(val stamp: Long, val scan: Scan)
    private class Slot {
        var cached: CachedScan? = null
    }

    /** The caller supplies the text captured for this revision, even if the editor has since changed. */
    fun scan(document: Document, stamp: Long, text: CharSequence): Scan {
        val slot = document.getUserData(CACHE) ?: synchronized(CACHE) {
            document.getUserData(CACHE) ?: Slot().also { document.putUserData(CACHE, it) }
        }
        return synchronized(slot) {
            slot.cached?.takeIf { it.stamp == stamp }?.scan ?: scan(text).also {
                if (document.modificationStamp == stamp) {
                    slot.cached = CachedScan(stamp, it)
                }
            }
        }
    }

    fun scan(text: CharSequence): Scan {
        if ('#' !in text) return EMPTY
        var splice = text.indexOf("\\\n")
        if (splice < 0) return scan(text, text, null)

        // Splicing precedes comment and token recognition (including in // comments).
        val splices = IntArrayList()
        while (splice >= 0) {
            ProgressManager.checkCanceled()
            splices.add(splice - 2 * splices.size)
            splice = text.indexOf("\\\n", splice + 2)
        }
        val source = SplicedSource(text, splices)
        return scan(text, source, source)
    }

    private fun scan(
        text: CharSequence,
        source: CharSequence,
        spliced: SplicedSource?,
    ): Scan {
        fun original(index: Int) = spliced?.original(index) ?: index

        val directives = mutableListOf<Directive>()
        var complete = true
        var physical = 0
        var line = 1
        fun lineAt(offset: Int): Int {
            while (physical < offset) {
                if (text[physical++] == '\n') line++
            }
            return line
        }

        var pos = 0
        var start = 0
        var atStart = true
        var afterHash = false
        var hash = 0
        var keyword = -1
        var operand = -1
        while (pos <= source.length) {
            val c = if (pos < source.length) source[pos] else '\n'
            if (c == '\n') {
                ProgressManager.checkCanceled()
                val end = if (pos == source.length) text.length else original(pos) + 1
                if (keyword >= 0) {
                    val name = source.substring(keyword, operand)
                    // Rewriting a keyword that itself spans physical lines is ambiguous.
                    val keywordOffset = original(keyword)
                    if (!text.startsWith(name, keywordOffset)) {
                        complete = false
                    }
                    directives.add(Directive(
                        name, start, original(hash), keywordOffset, original(operand - 1) + 1,
                        end, lineAt(keywordOffset), lineAt(end),
                    ))
                }
                start = end
                atStart = true
                afterHash = false
                keyword = -1
                pos++
                continue
            }
            when {
                c == ' ' || c == '\t' || c == '\r' -> pos++
                c == '/' && source.getOrNull(pos + 1) == '/' -> {
                    pos = source.indexOf('\n', pos + 2).let { if (it < 0) source.length else it }
                }
                c == '/' && source.getOrNull(pos + 1) == '*' -> {
                    val end = source.indexOf("*/", pos + 2)
                    if (end < 0) return Scan(directives, complete = false)
                    pos = end + 2
                }
                atStart && c == '#' -> {
                    hash = pos
                    afterHash = true
                    atStart = false
                    pos++
                }
                afterHash && (c.isLetter() || c == '_') -> {
                    keyword = pos
                    while (pos < source.length && (source[pos].isLetterOrDigit() || source[pos] == '_')) pos++
                    operand = pos
                    afterHash = false
                }
                else -> {
                    atStart = false
                    afterHash = false
                    if (c == '"' || c == '\'') {
                        pos = literalEnd(source, pos) ?: return Scan(directives, complete = false)
                    } else {
                        pos++
                    }
                }
            }
        }
        return Scan(directives, complete)
    }

    private fun literalEnd(source: CharSequence, quote: Int): Int? {
        val prefix = source.getOrNull(quote - 2)
        val delimiter = source[quote]
        if (delimiter == '"' && source.getOrNull(quote - 1) == 'R' &&
            (prefix == null || (!prefix.isLetterOrDigit() && prefix != '_'))) {
            return rawStringEnd(source, quote)
        }
        var pos = quote + 1
        while (pos < source.length && source[pos] != delimiter) {
            if (source[pos] == '\\') pos++
            pos++
        }
        return if (pos < source.length) pos + 1 else null
    }
}

/** A logical source view that stores a position for each splice instead of for each character. */
private class SplicedSource(private val text: CharSequence, private val splices: IntArrayList) : CharSequence {
    override val length = text.length - 2 * splices.size
    private var start = 0
    private var end = splices.getInt(0)
    private var removed = 0

    fun original(index: Int): Int {
        if (index !in start..<end) {
            var low = 0
            var high = splices.size
            // Adjacent splices have the same logical offset; skip all of them.
            while (low < high) {
                val middle = (low + high) ushr 1
                if (splices.getInt(middle) <= index) low = middle + 1
                else high = middle
            }
            start = if (low == 0) 0 else splices.getInt(low - 1)
            end = if (low == splices.size) length + 1 else splices.getInt(low)
            removed = 2 * low
        }
        return index + removed
    }

    override fun get(index: Int): Char {
        if (index !in indices) throw IndexOutOfBoundsException(index)
        return text[original(index)]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        if (endIndex > length || startIndex !in 0..endIndex) {
            throw IndexOutOfBoundsException("$startIndex..$endIndex")
        }
        if (startIndex == endIndex) return ""
        val from = original(startIndex)
        val until = original(endIndex - 1) + 1
        if (until - from == endIndex - startIndex) return text.subSequence(from, until)
        return buildString(endIndex - startIndex) {
            for (index in startIndex..<endIndex) append(this@SplicedSource[index])
        }
    }

    override fun toString(): String = subSequence(0, length).toString()
}

/** End of a Slang raw string starting at the quote immediately after its R prefix. */
internal fun rawStringEnd(text: CharSequence, quote: Int): Int? {
    val open = text.indexOf('(', quote + 1)
    if (open < 0) return null
    val close = ")" + text.subSequence(quote + 1, open) + "\""
    val end = text.indexOf(close, open + 1)
    return if (end < 0) null else end + close.length
}
