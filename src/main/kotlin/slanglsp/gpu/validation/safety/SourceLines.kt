package slanglsp.gpu.validation.safety

import com.intellij.openapi.progress.ProgressManager

/** One immutable document snapshot per compiler input. Build its line index only for reported sites. */
internal class SourceLines(val text: String) {
    private val starts by lazy(LazyThreadSafetyMode.NONE, ::indexLines)

    private fun indexLines(): IntArray {
        var offsets = IntArray(64)
        var count = 1
        var start = 0
        while (true) {
            if (count and 1023 == 1) ProgressManager.checkCanceled()
            val newline = text.indexOf('\n', start)
            if (newline < 0) break
            start = newline + 1
            if (count == offsets.size) offsets = offsets.copyOf(count * 2)
            offsets[count++] = start
        }
        return offsets.copyOf(count)
    }

    val unambiguous by lazy(LazyThreadSafetyMode.NONE) { "#line" !in text && "##" !in text }

    fun line(offset: Int): Int {
        val index = starts.binarySearch(offset)
        return if (index >= 0) index + 1 else -index - 1
    }

    fun start(line: Int) = starts[line - 1]

    /** SPIR-V columns count Unicode code points; IntelliJ offsets count UTF-16 code units. */
    fun offset(row: Long, column: Long): Int? {
        if (row !in 1..text.length.toLong() || column !in 1..4096L) return null
        var offset = starts.getOrNull(row.toInt() - 1) ?: return null
        repeat(column.toInt() - 1) {
            if (offset >= text.length || text[offset] == '\n') return null
            offset += Character.charCount(text.codePointAt(offset))
        }
        return offset.takeIf { it < text.length && text[it] != '\n' }
    }
}
