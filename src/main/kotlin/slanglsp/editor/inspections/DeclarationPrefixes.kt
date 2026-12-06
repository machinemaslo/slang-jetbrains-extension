package slanglsp.editor.inspections

import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import java.lang.ref.WeakReference
import java.util.Arrays
import java.util.regex.Pattern

/** Shares declaration boundaries across a snapshot's readers; each traversal owns its modifier matcher. */
internal class DeclarationPrefixes private constructor(private val text: String, private val boundaries: Boundaries) {
    constructor(text: String) : this(text, Boundaries())

    class Prefix(val start: Int, private val externalModifier: Boolean, val staticConstant: Boolean) {
        fun isExternal(name: String): Boolean = name == "main" || externalModifier
    }

    private val modifiers = Int2ObjectOpenHashMap<Modifiers>()
    private val matcher by lazy(LazyThreadSafetyMode.NONE) { declarationModifiers.matcher(text) }

    fun start(end: Int): Int = boundaries.at(text, end).start

    fun at(end: Int, limit: Int = 0): Prefix {
        val (begin, nextDelimiter) = boundaries.at(text, end)
        val start = maxOf(begin, minOf(limit, end))
        if (start == end) return Prefix(start, externalModifier = false, staticConstant = false)

        val matches = modifiers.get(start) ?: match(start, nextDelimiter).also { modifiers.put(start, it) }
        val clipped = matches.clipped?.get(end) ?: 0
        val static = matches.staticEnd <= end || clipped and STATIC != 0
        val constant = matches.constEnd <= end || clipped and CONST != 0
        val external = matches.externalEnd <= end || clipped and EXTERNAL != 0
        return Prefix(start, external, static && constant)
    }

    @JvmRecord
    private data class Span(val start: Int, val end: Int)

    private class Boundaries {
        private val delimiters = IntArrayList()
        private var scanned = 0

        @Synchronized
        fun at(text: String, offset: Int): Span {
            val known = delimiters.size
            if (known == 0 || delimiters.getInt(known - 1) < offset) {
                while (scanned < text.length) {
                    if (scanned and 1023 == 0) ProgressManager.checkCanceled()
                    val index = scanned++
                    if (text[index] in ";{}") {
                        delimiters.add(index)
                        if (index >= offset) break
                    }
                }
            }
            val found = Arrays.binarySearch(delimiters.elements(), 0, delimiters.size, offset)
            val next = if (found >= 0) found else -found - 1
            val start = if (next == 0) 0 else delimiters.getInt(next - 1) + 1
            val end = if (next < delimiters.size) delimiters.getInt(next) else text.length
            return Span(start, end)
        }
    }

    private fun match(start: Int, endOffset: Int): Modifiers {
        matcher.region(start, endOffset)
        val matches = Modifiers()
        while (matcher.find()) {
            ProgressManager.checkCanceled()
            val end = matcher.end(1)
            val modifier = when (matcher.group(2)) {
                "static" -> STATIC
                "const" -> CONST
                else -> EXTERNAL
            }
            if (matcher.start(3) >= 0) {
                when (modifier) {
                    STATIC -> matches.staticEnd = minOf(matches.staticEnd, end)
                    CONST -> matches.constEnd = minOf(matches.constEnd, end)
                    EXTERNAL -> matches.externalEnd = minOf(matches.externalEnd, end)
                }
            } else {
                // A prefix ending inside a word used to have a word boundary at the cut.
                val cuts = matches.clipped ?: Int2IntOpenHashMap().also { matches.clipped = it }
                cuts.put(end, modifier)
            }
        }
        return matches
    }

    private class Modifiers {
        var staticEnd = Int.MAX_VALUE
        var constEnd = Int.MAX_VALUE
        var externalEnd = Int.MAX_VALUE
        var clipped: Int2IntOpenHashMap? = null
    }

    private class Snapshot(val stamp: Long, text: String) {
        val text = WeakReference(text)
        val boundaries = Boundaries()
    }

    companion object {
        private val snapshotKey = Key.create<Snapshot>("slang.declarationBoundaries")

        fun forSnapshot(document: Document, stamp: Long, text: String): DeclarationPrefixes {
            val snapshot = synchronized(snapshotKey) {
                val previous = document.getUserData(snapshotKey)
                previous?.takeIf { it.stamp == stamp && it.text.get() == text } ?: Snapshot(stamp, text).also {
                    if (document.modificationStamp == stamp) {
                        document.putUserData(snapshotKey, it)
                    }
                }
            }
            return DeclarationPrefixes(text, snapshot.boundaries)
        }
    }
}

private const val STATIC = 1
private const val CONST = 2
private const val EXTERNAL = 4
// Look ahead so an attribute's clipped match cannot hide a full modifier at the next position.
private val declarationModifiers = Pattern.compile(
    """(?=((?:\b(static|const)|\b(?:export|extern|__extern_cpp|__exported|override)|\[\s*(?:shader|numthreads|extern|__extern|require))(\b)?))""",
)
