package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import slanglsp.SlangBundle
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.SlangLanguage
import slanglsp.language.callableOperand

/** Shared presentation for native hover definitions; symbol adapters supply the source details. */
internal data class HoverDefinition(
    val signature: String,
    val title: String? = null,
    val name: Name? = null,
    val structOwner: String? = null,
    val constantValue: String? = null,
    val constantSize: String? = null,
    val details: List<String> = emptyList(),
) {
    data class Name(val range: TextRange, val color: TextAttributesKey)

    fun render(project: Project, highlightedSignature: HtmlChunk? = null): HtmlChunk = DocumentationMarkup.DEFINITION_ELEMENT.child(
        DocumentationMarkup.PRE_ELEMENT.child(HtmlChunk.raw(lines(project, highlightedSignature).joinToString("<br>"))),
    )

    private fun lines(project: Project, highlightedSignature: HtmlChunk?): List<HtmlChunk> = buildList {
        title?.let { add(HtmlChunk.text(it)) }
        add(highlightedSignature ?: renderSignature(project))
        if (structOwner != null) {
            val keyword = styledText(SyntaxColors.KEYWORD, SlangBundle.message("documentation.struct"))
            val owner = SlangBundle.message("documentation.in.struct", keyword, StringUtil.escapeXmlEntities(structOwner))
            add(HtmlChunk.raw("&nbsp;&nbsp;$owner"))
        }
        if (constantValue != null) {
            val value = SlangBundle.message("documentation.constant.value", highlighted(project, constantValue))
            add(HtmlChunk.raw("&nbsp;&nbsp;$value"))
        }
        if (constantSize != null) {
            val size = SlangBundle.message("documentation.constant.size", highlighted(project, constantSize))
            add(HtmlChunk.raw("&nbsp;&nbsp;$size"))
        }
        if (details.isNotEmpty()) {
            add(HtmlChunk.empty())
            details.forEach { add(HtmlChunk.text(it)) }
        }
    }

    private fun renderSignature(project: Project): HtmlChunk {
        // slangd prints kernel dispatch as `func (kernel)()`, with no operator before the operand.
        val callable = name ?: signature.takeIf { it.startsWith("func (") }?.let {
            callableOperand(it, "func (".length)?.let { range -> Name(range, SyntaxColors.FUNCTION) }
        }
        if (callable == null) {
            return HtmlChunk.raw(highlighted(project, signature))
        }

        val range = callable.range
        val label = styledText(callable.color, range.substring(signature))
        val suffix = signature.substring(range.endOffset)
        val leadingSpace = suffix.takeWhile { it == ' ' || it == '\t' }
        return HtmlChunk.raw(buildString {
            append(highlighted(project, signature.substring(0, range.startOffset)))
            append(HtmlChunk.raw(label).bold())
            // The snippet renderer strips leading indentation from the fragment.
            append("&nbsp;".repeat(leadingSpace.sumOf { if (it == '\t') 4 else 1 }))
            append(highlighted(project, suffix.substring(leadingSpace.length)))
        })
    }

    private fun highlighted(project: Project, code: String): String =
        HtmlSyntaxInfoUtil.appendHighlightedByLexerAndEncodedAsHtmlCodeSnippet(
            StringBuilder(), project, SlangLanguage.INSTANCE, code, 1f,
        ).toString().replace("\n", "<br>")

    private fun styledText(color: TextAttributesKey, text: String): String {
        val escaped = StringUtil.escapeXmlEntities(text)
        val attributes = EditorColorsManager.getInstance().globalScheme.getAttributes(color) ?: return escaped
        return HtmlSyntaxInfoUtil.appendStyledSpan(StringBuilder(), attributes, escaped, 1f).toString()
    }
}
