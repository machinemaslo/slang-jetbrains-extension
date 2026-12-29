package slanglsp.highlighting

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.ex.MarkupModelEx
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import java.lang.ref.WeakReference

internal data class CodeSpan(val text: String, val key: TextAttributesKey?)

/** Reuse the editor lexer for generated text and declarations without an open editor. */
internal fun codeSpans(code: String): List<CodeSpan> = buildList {
    val lexer = SlangSyntaxHighlighter.highlightingLexer
    lexer.start(code)
    while (true) {
        val type = lexer.tokenType ?: break
        add(CodeSpan(lexer.tokenText, SlangSyntaxHighlighter.getTokenHighlights(type).firstOrNull()))
        lexer.advance()
    }
}

internal class SourceColors(editor: Editor?, val spans: List<CodeSpan>) {
    private val source = WeakReference(editor)
    val scheme get() = source.get()?.takeUnless { it.isDisposed }?.colorsScheme ?: EditorColorsManager.getInstance().globalScheme
}

private fun sourceEditor(project: Project, document: Document?): Editor? {
    if (document == null) return null
    val editors = EditorFactory.getInstance().getEditors(document, project).filterNot { it.isDisposed }
    return editors.firstOrNull { it.contentComponent.isFocusOwner } ?: editors.firstOrNull()
}

internal fun sourceScheme(project: Project, document: Document): EditorColorsScheme =
    sourceEditor(project, document)?.colorsScheme ?: EditorColorsManager.getInstance().globalScheme

/** Read the same lexical tokens and semantic overlays that paint the source. Never start analysis here. */
internal fun sourceColors(project: Project, document: Document?, start: Int, code: String): SourceColors {
    val editor = sourceEditor(project, document)
    val end = start + code.length
    if (document == null || start < 0 || end > document.textLength ||
        !document.immutableCharSequence.regionMatches(start, code, 0, code.length)
    ) return SourceColors(editor, codeSpans(code))

    val semantic = mutableMapOf<TextRange, TextAttributesKey>()
    val model = DocumentMarkupModel.forDocument(document, project, false) as? MarkupModelEx
    model?.processRangeHighlightersOverlappingWith(start, end) {
        if (it.isValid && it.layer == HighlighterLayer.ADDITIONAL_SYNTAX) {
            val key = it.textAttributesKey
            if (key != null) semantic[TextRange(it.startOffset, it.endOffset)] = key
        }
        true
    }
    val tokens = editor?.highlighter?.createIterator(start)
    if (tokens == null || tokens.atEnd() || tokens.start != start) {
        var offset = start
        return SourceColors(editor, codeSpans(code).map { span ->
            val key = semantic[TextRange.from(offset, span.text.length)]
            offset += span.text.length
            if (key == null) span else CodeSpan(span.text, key)
        })
    }
    val spans = buildList {
        while (!tokens.atEnd() && tokens.start < end) {
            val range = TextRange(tokens.start, minOf(tokens.end, end))
            val key = semantic[range] ?: SlangSyntaxHighlighter.getTokenHighlights(tokens.tokenType).firstOrNull()
            add(CodeSpan(code.substring(range.startOffset - start, range.endOffset - start), key))
            tokens.advance()
        }
    }
    return SourceColors(editor, spans)
}

internal fun List<CodeSpan>.sliceSpans(start: Int, end: Int): List<CodeSpan> = buildList {
    var offset = 0
    for (span in this@sliceSpans) {
        if (offset >= end) break
        val next = offset + span.text.length
        if (next > start) {
            add(CodeSpan(span.text.substring(maxOf(0, start - offset), minOf(next, end) - offset), span.key))
        }
        offset = next
    }
}

internal fun List<CodeSpan>.syntaxHtml(scheme: EditorColorsScheme): String = buildString {
    for ((text, key) in this@syntaxHtml) {
        val escaped = StringUtil.escapeXmlEntities(text).replace("\t", "    ").replace(" ", "&#32;").replace("\n", "<br>")
        val attributes = key?.let(scheme::getAttributes)
        if (attributes == null) append(escaped)
        else HtmlSyntaxInfoUtil.appendStyledSpan(this, attributes, escaped, 1f)
    }
}
