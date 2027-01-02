package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.fileEditor.FileDocumentManager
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

internal fun sourceDefinition(name: PsiElement, range: TextRange, title: String): HoverDefinition =
    HoverDefinition(
        range.subSequence(name.containingFile.viewProvider.contents).toString(),
        title,
        name.textRange.shiftLeft(range.startOffset),
        sourceStart = range.startOffset,
    )

internal fun functionDefinition(name: PsiElement, range: TextRange) =
    sourceDefinition(name, range, SlangBundle.message("documentation.function"))

/** Shared presentation for native hover definitions; symbol adapters supply the source details. */
internal data class HoverDefinition(
    val signature: String,
    val title: String? = null,
    val name: TextRange? = null,
    val structOwner: String? = null,
    val constantValue: String? = null,
    val constantSize: String? = null,
    val storage: ShaderStorage? = null,
    val details: List<ShaderProperty> = emptyList(),
    val sourceStart: Int = -1,
    val layout: LayoutDetails? = null,
    val field: FieldLayout? = null,
) {
    data class Prepared(val definition: HoverDefinition, val scheme: EditorColorsScheme, val spans: List<CodeSpan>) {
        fun render(): HtmlChunk = DocumentationMarkup.DEFINITION_ELEMENT.child(
            DocumentationMarkup.PRE_ELEMENT.child(HtmlChunk.raw(definition.lines(scheme, spans).joinToString("<br>"))),
        )
    }

    fun render(project: Project, document: Document? = null, declaration: PsiElement? = null): HtmlChunk =
        prepare(project, document, declaration).render()

    fun prepare(project: Project, document: Document?, declaration: PsiElement?): Prepared {
        val source = declaration?.containingFile?.viewProvider?.document ?: document
        val start = when {
            declaration == null -> sourceStart
            name != null -> declaration.textOffset - name.startOffset
            else -> SourceFunctionSignature.rangeAt(declaration)?.startOffset ?: sourceStart
        }
        val colors = sourceColors(project, source, start, signature)
        val scheme = if (document == null || document === source) colors.scheme else sourceScheme(project, document)
        val origin = document?.takeUnless { it === source }?.let(FileDocumentManager.getInstance()::getFile)
        return Prepared(declaration?.let { withLayout(it, origin) } ?: this, scheme, colors.spans)
    }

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
        val metrics = storage != null || constantValue != null || constantSize != null || layout != null || field != null
        if (metrics || details.isNotEmpty()) add(HtmlChunk.empty())
        storage?.let {
            add(HtmlChunk.tag("span").child(HtmlChunk.text(SlangBundle.message("documentation.shader.storage")).bold())
                .addText(" ").addText(it.label))
        }
        if (layout != null || field != null) {
            val label = if (layout?.stride != null || field?.emitted == true) SlangBundle.message("documentation.shader.memory.layout")
            else SlangBundle.message("documentation.shader.calculated")
            val heading = HtmlChunk.tag("span").child(HtmlChunk.text(label).bold())
            val context = layout?.context ?: field?.context
            add(if (context == null) heading else heading.addText(" ").addText(context))
        }
        constantValue?.let { metric(SlangBundle.message("documentation.constant.value"), it) }
        (layout?.size?.toString() ?: constantSize)?.let {
            val label = if (layout?.stride != null) SlangBundle.message("documentation.shader.extent")
            else SlangBundle.message("documentation.constant.size")
            metric(label, it)
        }
        layout?.alignment?.let { metric(SlangBundle.message("documentation.alignment"), it.toString()) }
        if (layout?.stride != null && storage == null && details.isEmpty()) {
            metric(SlangBundle.message("documentation.shader.stride"), layout.stride.toString())
        }
        if (layout != null && layout.padding > 0) {
            metric(SlangBundle.message("documentation.wasted.padding"), layout.padding.toString())
        }
        field?.let {
            metric(SlangBundle.message("documentation.constant.size"), it.member.size.toString(), it.padding)
            it.member.step?.let { step ->
                val label = when (it.member.rowMajor) {
                    true -> SlangBundle.message("documentation.shader.row.stride")
                    false -> SlangBundle.message("documentation.shader.column.stride")
                    null -> SlangBundle.message("documentation.shader.stride")
                }
                metric(label, step.toString())
            }
            it.member.alignment?.let { alignment -> metric(SlangBundle.message("documentation.alignment"), alignment.toString()) }
            metric(SlangBundle.message("documentation.shader.member.offset") + ":", it.member.offset.toString())
        }
        if (details.isNotEmpty()) add(details.propertyText(scheme))
    }
}
