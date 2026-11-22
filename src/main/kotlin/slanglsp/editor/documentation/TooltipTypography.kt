package slanglsp.editor.documentation

import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.util.text.HtmlChunk

/** Use the configured editor typeface for the whole tooltip, without overriding popup text size. */
internal fun withTooltipFont(html: String, scheme: EditorColorsScheme): String {
    val family = scheme.getFont(EditorFontType.PLAIN).family.replace("\\", "\\\\").replace("'", "\\'")
    return HtmlChunk.div().attr("style", "font-family: '$family'").child(HtmlChunk.raw(html)).toString()
}
