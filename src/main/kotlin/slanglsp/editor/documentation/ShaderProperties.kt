package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.util.text.HtmlChunk
import slanglsp.SlangBundle.message
import slanglsp.highlighting.CodeSpan
import slanglsp.highlighting.codeSpans
import slanglsp.highlighting.syntaxHtml

/** Keep the value separate from the label so that source text never becomes HTML. */
internal data class ShaderProperty(
    val label: String,
    val value: String? = null,
    val bytes: Boolean = false,
    val description: Boolean = false,
    val sameLine: Boolean = false,
)

internal fun metricValue(value: String, scheme: EditorColorsScheme): HtmlChunk {
    val spans = if (value.all(Char::isDigit)) {
        listOf(CodeSpan(value, DefaultLanguageHighlighterColors.NUMBER))
    } else codeSpans(value)
    return HtmlChunk.raw(spans.syntaxHtml(scheme))
}

internal fun List<ShaderProperty>.propertyLines(scheme: EditorColorsScheme): HtmlChunk {
    if (isEmpty()) return HtmlChunk.empty()
    return DocumentationMarkup.CONTENT_ELEMENT.child(DocumentationMarkup.PRE_ELEMENT.child(propertyText(scheme)))
}

internal fun List<ShaderProperty>.propertyText(scheme: EditorColorsScheme): HtmlChunk {
    var result = HtmlChunk.tag("span")
    for ((index, property) in withIndex()) {
        val (label, value, bytes, description, sameLine) = property
        if (index > 0) {
            result = when {
                !sameLine -> result.child(HtmlChunk.br())
                this[index - 1].value == null -> result.addText(" ")
                else -> result.addText(", ")
            }
        }
        if (description) {
            result = if (value == null) result.addText(label)
            else result.child(HtmlChunk.text("$label:").bold()).addText(" $value")
            continue
        }
        val heading = value == null && getOrNull(index + 1)?.sameLine != true
        result = when {
            sameLine -> result.addText(label)
            heading -> result.child(HtmlChunk.text(label).bold())
            else -> result.child(HtmlChunk.text("$label:").bold())
        }
        if (value != null) result = result.addText(" ").child(metricValue(value, scheme))
        if (bytes) result = result.addText(" ").child(DocumentationMarkup.GRAYED_ELEMENT.addText(message("vision.byteUnit")))
    }
    return result
}
