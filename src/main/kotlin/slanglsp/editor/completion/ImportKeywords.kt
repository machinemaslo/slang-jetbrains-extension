package slanglsp.editor.completion

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntImmutableList
import it.unimi.dsi.fastutil.ints.IntList
import slanglsp.language.SourceEdit

/** Tracks raw keyword offsets. The editor highlighter decides which hits are actual tokens. */
@Service
internal class ImportKeywords : Disposable {
    class Offsets(val imports: IntList, val modules: IntList)

    private class Snapshot(val stamp: Long, val offsets: Offsets, val pending: SourceEdit? = null)

    private val cache = Key.create<Snapshot>("slang.completion.importKeywords")

    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val document = event.document
                val previous = document.getUserData(cache) ?: return
                if (previous.stamp != event.oldTimeStamp || event.isWholeTextReplaced) {
                    document.putUserData(cache, null)
                    return
                }

                // Typing only records the affected range; keyword hits stay untouched until queried.
                val edit = SourceEdit(event)
                val pending = previous.pending?.then(edit) ?: edit
                document.putUserData(cache, Snapshot(document.modificationStamp, previous.offsets, pending))
            }
        }, this)
    }

    override fun dispose() = Unit

    fun offsets(document: Document, text: CharSequence): Offsets {
        val stamp = document.modificationStamp
        val previous = document.getUserData(cache)?.takeIf { it.stamp == stamp }
        val offsets = if (previous != null) {
            val edit = previous.pending ?: return previous.offsets
            Offsets(
                updated(previous.offsets.imports, text, "import", edit),
                updated(previous.offsets.modules, text, "module", edit),
            )
        } else {
            Offsets(find(text, "import", 0, text.length), find(text, "module", 0, text.length))
        }

        if (document.modificationStamp == stamp) {
            document.putUserData(cache, Snapshot(stamp, offsets))
        }
        return offsets
    }

    private fun updated(previous: IntList, text: CharSequence, word: String, edit: SourceEdit): IntList {
        // A newly formed keyword can start up to word.length - 1 characters before the edit.
        val start = maxOf(0, edit.start - word.length + 1)
        val before = previous.lowerBound(start)
        val after = previous.lowerBound(edit.oldEnd)
        val inserted = find(text, word, start, edit.newEnd)
        val shift = edit.newEnd - edit.oldEnd
        if (before == after && inserted.isEmpty() && (shift == 0 || after == previous.size)) return previous

        val suffix = before + inserted.size
        val offsets = IntArray(suffix + previous.size - after)
        previous.getElements(0, offsets, 0, before)
        inserted.getElements(0, offsets, before, inserted.size)
        if (shift == 0) {
            previous.getElements(after, offsets, suffix, previous.size - after)
        } else {
            for (index in after until previous.size) {
                offsets[suffix + index - after] = previous.getInt(index) + shift
            }
        }
        return IntImmutableList(offsets)
    }

    private fun find(text: CharSequence, word: String, start: Int, end: Int): IntList {
        val lastStart = minOf(end, text.length - word.length + 1)
        var hits: IntArrayList? = null
        var offset = start
        while (offset < lastStart) {
            ProgressManager.checkCanceled()
            val hit = StringUtil.indexOf(text, word, offset, lastStart + word.length - 1)
            if (hit < 0) break
            val found = hits ?: IntArrayList().also { hits = it }
            found.add(hit)
            offset = hit + 1
        }
        return hits?.let { IntImmutableList(it.toIntArray()) } ?: IntImmutableList.of()
    }
}

internal fun IntList.lowerBound(offset: Int, from: Int = 0): Int {
    var start = from
    var end = size
    while (start < end) {
        val middle = (start + end) ushr 1
        if (getInt(middle) < offset) {
            start = middle + 1
        } else {
            end = middle
        }
    }
    return start
}
