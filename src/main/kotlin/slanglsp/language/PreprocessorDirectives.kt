package slanglsp.language

import com.intellij.openapi.progress.ProgressManager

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
    fun scan(text: CharSequence, allowIncomplete: Boolean = false): List<Directive>? {
        if ('#' !in text) return emptyList()
        if ("\\\n" !in text) return scan(text, text, null, allowIncomplete)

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
        return scan(text, source, offsets, allowIncomplete)
    }

    private fun scan(
        text: CharSequence,
        source: CharSequence,
        offsets: IntArray?,
        allowIncomplete: Boolean,
    ): List<Directive>? {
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
        var hash = 0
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
                    if (!allowIncomplete && !text.startsWith(name, keywordOffset)) return null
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
            val c = source[pos]
            when {
                c == ' ' || c == '\t' || c == '\r' -> pos++
                source.startsWith("//", pos) -> {
                    pos = source.indexOf('\n', pos + 2).let { if (it < 0) source.length else it }
                }
                source.startsWith("/*", pos) -> {
                    val end = source.indexOf("*/", pos + 2)
                    if (end < 0) return directives.takeIf { allowIncomplete }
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
                        pos = literalEnd(source, pos) ?: return directives.takeIf { allowIncomplete }
                    } else {
                        pos++
                    }
                }
            }
        }
        return directives
    }

    private fun literalEnd(source: CharSequence, quote: Int): Int? {
        val prefix = source.getOrNull(quote - 2)
        if (source[quote] == '"' && source.getOrNull(quote - 1) == 'R' &&
            (prefix == null || (!prefix.isLetterOrDigit() && prefix != '_'))) {
            return rawStringEnd(source, quote)
        }
        var pos = quote + 1
        while (pos < source.length && source[pos] != source[quote]) {
            if (source[pos] == '\\') pos++
            pos++
        }
        return if (pos < source.length) pos + 1 else null
    }
}

/** End of a Slang raw string starting at the quote immediately after its R prefix. */
internal fun rawStringEnd(text: CharSequence, quote: Int): Int? {
    val open = text.indexOf('(', quote + 1)
    if (open < 0) return null
    val close = ")" + text.subSequence(quote + 1, open) + "\""
    val end = text.indexOf(close, open + 1)
    return if (end < 0) null else end + close.length
}
