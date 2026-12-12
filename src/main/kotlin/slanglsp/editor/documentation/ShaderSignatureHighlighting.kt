package slanglsp.editor.documentation

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.editor.richcopy.SyntaxInfoBuilder
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.shaderDeclarationModifiers

/** Match slangd's `type` highlighting for shader attribute names in the local hover snippet. */
internal fun highlightShaderSignature(project: Project, signature: String): HtmlChunk? {
    if ('[' !in signature || signature.length > SHADER_SOURCE_LIMIT) return null

    val code = signature.trimIndent().replace("\t", "    ")
    val file = PsiFileFactory.getInstance(project).createFileFromText(SlangLanguage.INSTANCE, code)
    val ranges = shaderAttributeRanges(file)
    val scheme = EditorColorsManager.getInstance().globalScheme
    val attributes = scheme.getAttributes(SyntaxColors.TYPE_NAME)
    val iterator = if (ranges.isNotEmpty() && attributes != null) AttributeRanges(ranges, attributes) else null
    val html = HtmlSyntaxInfoUtil.getHtmlContent(file, code, iterator, scheme, 0, code.length) ?: return null
    return HtmlChunk.raw(html.toString().replace("\n", "<br>"))
}

private fun shaderAttributeRanges(file: PsiFile): List<TextRange> = buildList {
    var token = file.firstChild
    var atAttributeStart = true
    while (token != null) {
        if (atAttributeStart && token.node.elementType === SlangLexer.LBRACKET) {
            val close = token.shaderDelimiter("[", "]")
            if (close != null) {
                shaderAttributes(token, close) {
                    file.findElementAt(it.offset)?.textRange?.let(::add)
                }
                token = close.adjacentCodeToken()
                continue
            }
        }

        atAttributeStart = when (token.node.elementType) {
            SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT -> atAttributeStart
            SlangLexer.LPAREN, SlangLexer.COMMA -> true
            SlangLexer.KEYWORD -> token.text in shaderDeclarationModifiers
            else -> false
        }
        token = token.adjacentCodeToken()
    }
}

private class AttributeRanges(
    private val ranges: List<TextRange>,
    private val attributes: TextAttributes,
) : SyntaxInfoBuilder.RangeIterator {
    private var index = -1

    override fun atEnd(): Boolean = index + 1 >= ranges.size

    override fun advance() {
        index++
    }

    override fun getRangeStart(): Int = ranges[index].startOffset

    override fun getRangeEnd(): Int = ranges[index].endOffset

    override fun getTextAttributes(): TextAttributes = attributes

    override fun dispose() = Unit
}
