package slanglsp.editor.inspections

import com.intellij.codeInspection.SuppressionUtil
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.Strings
import com.intellij.util.text.CharArrayUtil
import slanglsp.language.SlangLexer
import slanglsp.language.forEachCodeToken

internal const val NO_INSPECTION_TAG = "noinspection"

/** Source suppressions for a single document revision, shared by editor and batch analysis. */
internal class InspectionSuppressions private constructor(
    private val header: List<Marker>,
    private val lines: Map<Int, Marker>,
) {
    fun suppressesFile(id: String): Boolean = header.any { it.mentions(id) }

    fun suppresses(document: Document, offset: Int, id: String): Boolean =
        suppressesFile(id) || lines.isNotEmpty() && lines[document.getLineNumber(offset)]?.mentions(id) == true

    fun appendOffset(line: Int?): Int? =
        (if (line == null) header.firstOrNull() else lines[line])?.idsEnd

    private data class Marker(val ids: String, val idsEnd: Int) {
        fun mentions(id: String): Boolean = SuppressionUtil.isInspectionToolIdMentioned(ids, id)
    }

    companion object {
        fun forDocument(document: Document): InspectionSuppressions {
            val stamp = document.modificationStamp
            document.getUserData(suppressionsKey)?.let {
                if (it.stamp == stamp) return it.suppressions
            }
            val suppressions = scan(document)
            if (document.modificationStamp == stamp) {
                document.putUserData(suppressionsKey, Snapshot(stamp, suppressions))
            }
            return suppressions
        }

        private fun scan(document: Document): InspectionSuppressions {
            val text = document.immutableCharSequence
            val lastMarker = lastPossibleMarker(document, text)
            if (lastMarker < 0) return emptySuppressions

            val header = mutableListOf<Marker>()
            val lines = mutableMapOf<Int, Marker>()
            val fileMarker = SuppressionUtil.SUPPRESS_IN_FILE_LINE_COMMENT_PATTERN.matcher(text)
            val lineMarker = SuppressionUtil.SUPPRESS_IN_LINE_COMMENT_PATTERN.matcher(text)
            var inHeader = true
            forEachCodeToken(text, includeComments = true) { type, start, end ->
                if (start > lastMarker) return InspectionSuppressions(header, lines)
                when (type) {
                    SlangLexer.BLOCK_COMMENT -> Unit
                    SlangLexer.COMMENT -> {
                        if (!hasMarkerTag(text, start)) return@forEachCodeToken
                        val line = document.getLineNumber(start)
                        // Ignore trailing comments and comments that are part of a continued line.
                        if (end == document.getLineEndOffset(line) && !document.isContinuedLine(line) &&
                            hasOnlyIndentation(text, document.getLineStartOffset(line), start)) {
                            if (inHeader && fileMarker.region(start, end).matches()) {
                                header.add(Marker(fileMarker.group(1), fileMarker.end(1)))
                            } else if (line + 1 < document.lineCount && lineMarker.region(start, end).matches()) {
                                lines[line + 1] = Marker(lineMarker.group(1), lineMarker.end(1))
                            }
                        }
                    }
                    else -> inHeader = false
                }
            }
            return InspectionSuppressions(header, lines)
        }

        private fun lastPossibleMarker(document: Document, text: CharSequence): Int {
            // A plain mention of the tag is common in comments and strings. Only a plausible
            // standalone marker needs lexer validation, which still rules out literals and block comments.
            for (offset in text.length - 2 downTo 0) {
                if (offset and 4095 == 0) ProgressManager.checkCanceled()
                if (text[offset] != '/' || text[offset + 1] != '/' || !hasMarkerTag(text, offset)) continue
                val line = document.getLineNumber(offset)
                if (hasOnlyIndentation(text, document.getLineStartOffset(line), offset)) return offset
            }
            return -1
        }

        private fun hasMarkerTag(text: CharSequence, commentStart: Int): Boolean {
            val commentBody = commentStart + 2
            val filePrefix = SuppressionUtil.FILE_PREFIX
            val start = if (Strings.startsWith(text, commentBody, filePrefix)) {
                commentBody + filePrefix.length
            } else {
                commentBody
            }
            val tagStart = CharArrayUtil.shiftForward(text, start, MARKER_WHITESPACE)
            val tagEnd = tagStart + NO_INSPECTION_TAG.length
            return tagEnd < text.length && text[tagEnd] in MARKER_WHITESPACE &&
                Strings.startsWith(text, tagStart, NO_INSPECTION_TAG)
        }

        private fun hasOnlyIndentation(text: CharSequence, lineStart: Int, offset: Int): Boolean =
            (lineStart..<offset).all { text[it] == ' ' || text[it] == '\t' }

        private data class Snapshot(val stamp: Long, val suppressions: InspectionSuppressions)
        private val suppressionsKey = Key.create<Snapshot>("slang.inspection.suppressions")
        private val emptySuppressions = InspectionSuppressions(emptyList(), emptyMap())
        // The platform patterns use regex \s. Newlines cannot be inside a standalone line comment.
        private const val MARKER_WHITESPACE = " \t\u000B\u000C"
    }
}

internal fun Document.isContinuedLine(line: Int): Boolean {
    if (line == 0) return false
    val previousEnd = getLineEndOffset(line - 1)
    return previousEnd > getLineStartOffset(line - 1) && charsSequence[previousEnd - 1] == '\\'
}
