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
    val details: List<ShaderProperty> = emptyList(),
    val sourceStart: Int = -1,
    val layout: LayoutDetails? = null,
    val field: FieldLayout? = null,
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
        fun metric(label: String, value: String, padding: Long = 0) {
            var line = HtmlChunk.tag("span").child(HtmlChunk.text(label).bold()).addText(" ").child(metricValue(value, scheme))
            if (padding > 0) {
                line = line.addText(" (+ ").child(metricValue(padding.toString(), scheme))
                    .addText(" ${SlangBundle.message("documentation.field.padding")})")
            }
            add(line)
        }
        if (constantValue != null || constantSize != null || layout != null) add(HtmlChunk.empty())
        constantValue?.let { metric(SlangBundle.message("documentation.constant.value"), it) }
        (layout?.size?.toString() ?: constantSize)?.let { metric(SlangBundle.message("documentation.constant.size"), it) }
        layout?.let { metric(SlangBundle.message("documentation.alignment"), it.alignment.toString()) }
        if (layout != null && layout.padding > 0) {
            metric(SlangBundle.message("documentation.wasted.padding"), layout.padding.toString())
        }
        field?.let {
            add(HtmlChunk.empty())
            metric(SlangBundle.message("documentation.constant.size"), it.member.size.toString(), it.padding)
            metric(SlangBundle.message("documentation.alignment"), it.member.alignment.toString())
            metric(SlangBundle.message("documentation.shader.member.offset") + ":", it.member.offset.toString())
        }
        if (details.isNotEmpty()) {
            add(HtmlChunk.empty())
            add(details.propertyText(scheme))
        }
    }
}
