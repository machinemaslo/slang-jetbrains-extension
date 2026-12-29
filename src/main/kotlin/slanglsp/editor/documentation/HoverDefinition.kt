package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import slanglsp.SlangBundle
import slanglsp.highlighting.CodeSpan
import slanglsp.highlighting.codeSpans
import slanglsp.highlighting.sliceSpans
import slanglsp.highlighting.sourceColors
import slanglsp.highlighting.sourceScheme
import slanglsp.highlighting.syntaxHtml

/** Shared presentation for native hover definitions; symbol adapters supply the source details. */
internal data class HoverDefinition(
    val signature: String,
    val title: String? = null,
    val name: TextRange? = null,
    val structOwner: String? = null,
    val constantValue: String? = null,
    val constantSize: String? = null,
    val details: List<String> = emptyList(),
    val sourceStart: Int = -1,
) {
    fun render(project: Project, document: Document? = null, declaration: PsiElement? = null): HtmlChunk {
        val source = declaration?.containingFile?.viewProvider?.document ?: document
        val start = when {
            declaration == null -> sourceStart
            name != null -> declaration.textOffset - name.startOffset
            else -> SourceFunctionSignature.rangeAt(declaration)?.startOffset ?: sourceStart
        }
        val colors = sourceColors(project, source, start, signature)
        val scheme = document?.let { sourceScheme(project, it) } ?: colors.scheme
        return render(scheme, colors.spans)
    }

    fun render(scheme: EditorColorsScheme, spans: List<CodeSpan>): HtmlChunk = DocumentationMarkup.DEFINITION_ELEMENT.child(
        DocumentationMarkup.PRE_ELEMENT.child(HtmlChunk.raw(lines(scheme, spans).joinToString("<br>"))),
    )

    private fun lines(scheme: EditorColorsScheme, spans: List<CodeSpan>): List<HtmlChunk> = buildList {
        fun highlighted(code: String) = codeSpans(code).syntaxHtml(scheme)

        title?.let { add(HtmlChunk.text(it)) }
        if (name == null) {
            add(HtmlChunk.raw(spans.syntaxHtml(scheme)))
        } else {
            val prefix = spans.sliceSpans(0, name.startOffset).syntaxHtml(scheme)
            val label = spans.sliceSpans(name.startOffset, name.endOffset).syntaxHtml(scheme)
            val suffix = spans.sliceSpans(name.endOffset, signature.length).syntaxHtml(scheme)
            add(HtmlChunk.raw("$prefix<b>$label</b>$suffix"))
        }
        if (structOwner != null) {
            val keyword = highlighted(SlangBundle.message("documentation.struct"))
            val owner = SlangBundle.message("documentation.in.struct", keyword, StringUtil.escapeXmlEntities(structOwner))
            add(HtmlChunk.raw("&nbsp;&nbsp;$owner"))
        }
        if (constantValue != null) {
            val value = SlangBundle.message("documentation.constant.value", highlighted(constantValue))
            add(HtmlChunk.raw("&nbsp;&nbsp;$value"))
        }
        if (constantSize != null) {
            val size = SlangBundle.message("documentation.constant.size", highlighted(constantSize))
            add(HtmlChunk.raw("&nbsp;&nbsp;$size"))
        }
        if (details.isNotEmpty()) {
            add(HtmlChunk.empty())
            details.forEach { add(HtmlChunk.text(it)) }
        }
    }
}
