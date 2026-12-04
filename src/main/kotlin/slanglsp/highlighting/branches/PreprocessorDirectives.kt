package slanglsp.highlighting.branches

import com.intellij.openapi.progress.ProgressManager

/** UTF-16 offsets in the editor snapshot, including the complete logical directive line. */
internal data class Directive(
    val name: String,
    val start: Int,
    val keyword: Int,
    val operand: Int,
    val end: Int,
    val keywordLine: Int,
    val nextLine: Int,
)

/** Locate directives only. Their expressions, macro expansion and includes belong to slangc. */
internal object PreprocessorDirectives {
    fun scan(text: String): List<Directive>? {
        if ('#' !in text) return emptyList()
        if ("\\\n" !in text) return scan(text, text, null)

        // Splicing precedes comment and token recognition (including in // comments).
        val offsets = IntArray(text.length + 1)
        val source = buildString {
            var i = 0
            while (i < text.length) {
                if (text.startsWith("\\\n", i)) {
                    i += 2
                } else {
                    offsets[length] = i
                    append(text[i++])
                }
            }
            offsets[length] = text.length
        }
        return scan(text, source, offsets)
    }

    private fun scan(text: String, source: String, offsets: IntArray?): List<Directive>? {
        fun original(index: Int) = offsets?.get(index) ?: index

        val directives = mutableListOf<Directive>()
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
        var keyword = -1
        var operand = -1
        while (pos <= source.length) {
            if (pos == source.length || source[pos] == '\n') {
                ProgressManager.checkCanceled()
                val end = if (pos == source.length) text.length else original(pos) + 1
                if (keyword >= 0) {
                    val name = source.substring(keyword, operand)
                    // Rewriting a keyword that itself spans physical lines is ambiguous.
                    val keywordOffset = original(keyword)
                    if (!text.startsWith(name, keywordOffset)) return null
                    directives.add(Directive(
                        name, start, keywordOffset, keywordOffset + name.length,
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
            val c = source[pos]
            when {
                c == ' ' || c == '\t' || c == '\r' -> pos++
                source.startsWith("//", pos) -> {
                    pos = source.indexOf('\n', pos + 2).let { if (it < 0) source.length else it }
                }
                source.startsWith("/*", pos) -> {
                    val end = source.indexOf("*/", pos + 2)
                    if (end < 0) return null
                    pos = end + 2
                }
                atStart && c == '#' -> {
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
                        pos = literalEnd(source, pos) ?: return null
                    } else {
                        pos++
                    }
                }
            }
        }
        return directives
    }

    private fun literalEnd(source: String, quote: Int): Int? {
        val prefix = source.getOrNull(quote - 2)
        if (source[quote] == '"' && source.getOrNull(quote - 1) == 'R' &&
            (prefix == null || (!prefix.isLetterOrDigit() && prefix != '_'))) {
            val open = source.indexOf('(', quote + 1)
            if (open < 0) return null
            val close = ")" + source.substring(quote + 1, open) + "\""
            val end = source.indexOf(close, open + 1)
            return if (end < 0) null else end + close.length
        }
        var pos = quote + 1
        while (pos < source.length && source[pos] != source[quote]) {
            if (source[pos] == '\\') pos++
            pos++
        }
        return if (pos < source.length) pos + 1 else null
    }
}
