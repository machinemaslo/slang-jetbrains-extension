package slanglsp.editor.documentation

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.TailTypes
import com.intellij.codeInsight.completion.CompletionConfidence
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.TailTypeDecorator
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.util.ThreeState
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.DeclarationParameters
import slanglsp.language.SlangLexer

internal class DocumentationTagAnnotator : Annotator, DumbAware {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element.node.elementType !== SlangLexer.BLOCK_COMMENT) {
            return
        }
        val text = element.text
        if (!SourceDocumentation.isExplicitComment(text)) {
            return
        }
        val parameters by lazy { DocumentationEditing.parameters(element) }
        DocumentationEditing.tagRanges(text) { tag, name ->
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(tag.shiftRight(element.textOffset))
                .textAttributes(SyntaxColors.DOCUMENTATION_TAG)
                .create()
            if (name != null && parameters.any { it.name == name.range.substring(text) && it.generic == name.generic }) {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(name.range.shiftRight(element.textOffset))
                    .textAttributes(SyntaxColors.DOCUMENTATION_PARAMETER)
                    .create()
            }
        }
    }
}

internal class DocumentationCompletionContributor : CompletionContributor(), DumbAware {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        if (parameters.completionType != CompletionType.BASIC) {
            return
        }
        val context = DocumentationEditing.context(parameters.originalFile, parameters.offset) ?: return
        val prefix = result.withPrefixMatcher(context.prefix)
        when (context) {
            is DocumentationEditing.Context.Tag -> {
                for (command in SourceDocumentation.commands) {
                    prefix.addElement(
                        TailTypeDecorator.withTail(
                            LookupElementBuilder.create(command).withPresentableText("${context.marker}$command"),
                            TailTypes.insertSpaceType(),
                        ),
                    )
                }
                result.stopHere()
            }
            is DocumentationEditing.Context.Parameter -> {
                for (it in DocumentationEditing.parameters(context.comment)) {
                    if (it.generic == context.generic) {
                        prefix.addElement(LookupElementBuilder.create(it.name))
                    }
                }
            }
        }
    }
}

internal class DocumentationTypingHandler : TypedHandlerDelegate() {
    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if ((c == '\\' || c == '@') && SourceDocumentation.isSlang(file)) {
            AutoPopupController.getInstance(project).scheduleAutoPopup(editor) { committedFile ->
                DocumentationEditing.context(committedFile, editor.caretModel.offset) != null
            }
        }
        return Result.CONTINUE
    }
}

internal class DocumentationCompletionConfidence : CompletionConfidence() {
    override fun shouldSkipAutopopup(editor: Editor, contextElement: PsiElement, psiFile: PsiFile, offset: Int): ThreeState =
        if (DocumentationEditing.context(psiFile, offset) != null) ThreeState.NO else ThreeState.UNSURE
}

internal object DocumentationEditing {
    private val decoration = Regex("""^[ \t]*(?:(?:/\*[*!]?|\*)[ \t]*)?""")
    private val tag = Regex("""^[\\@]([a-z]+)(?=$|[ \t\[])""")
    private val tagPrefix = Regex("""([\\@])([a-z]*)""")
    private val parameterPrefix = Regex("""[\\@](param|tparam)(?:[ \t]*\[[^]\r\n]+])?[ \t]+([\p{L}_][\p{L}\p{N}_]*)?""")
    private val parameterName = Regex("""(?:[ \t]*\[[^]\r\n]+])?[ \t]+([\p{L}_][\p{L}\p{N}_]*)(?=[ \t]|$)""")

    sealed class Context(val prefix: String) {
        class Tag(prefix: String, val marker: String) : Context(prefix)
        class Parameter(prefix: String, val comment: PsiElement, val generic: Boolean) : Context(prefix)
    }

    fun context(file: PsiFile, offset: Int): Context? {
        if (!SourceDocumentation.isSlang(file) || offset <= 0) {
            return null
        }
        val leaf = file.findElementAt(offset - 1) ?: return null
        if (leaf.node.elementType !== SlangLexer.BLOCK_COMMENT) {
            return null
        }
        val text = leaf.text
        if (!SourceDocumentation.isExplicitComment(text)) {
            return null
        }
        val relative = offset - leaf.textOffset
        val end = if (text.endsWith("*/")) text.length - 2 else text.length
        if (relative !in 2..end) {
            return null
        }
        val prefix = proseLines(text.substring(0, relative)).lastOrNull()
            ?.takeIf { it.offset + it.text.length == relative }?.text ?: return null
        tagPrefix.matchEntire(prefix)?.let { return Context.Tag(it.groupValues[2], it.groupValues[1]) }
        parameterPrefix.matchEntire(prefix)?.let {
            return Context.Parameter(it.groupValues[2], leaf, it.groupValues[1] == "tparam")
        }
        return null
    }

    data class ParameterRange(val range: TextRange, val generic: Boolean)

    fun tagRanges(comment: String, accept: (TextRange, ParameterRange?) -> Unit) {
        for ((text, offset) in proseLines(comment.removeSuffix("*/"))) {
            val command = tag.find(text) ?: continue
            val name = command.groupValues[1]
            if (name in SourceDocumentation.commands) {
                val parameter = if (name == "param" || name == "tparam") {
                    parameterName.matchAt(text, command.range.last + 1)?.groups?.get(1)?.let {
                        ParameterRange(TextRange.from(offset + it.range.first, it.value.length), name == "tparam")
                    }
                } else {
                    null
                }
                accept(TextRange.from(offset, command.value.length), parameter)
            }
        }
    }

    fun parameters(comment: PsiElement): List<DeclarationParameters.Parameter> {
        val declaration = SourceDocumentation.declarationAfter(comment) ?: return emptyList()
        val text = comment.containingFile.viewProvider.contents
        val start = declaration.textRange.endOffset
        return buildList {
            DeclarationParameters.collect(text, start, minOf(start + 4096, text.length)) { add(it) }
        }
    }

    private data class Line(val text: String, val offset: Int)

    private fun proseLines(comment: String): Sequence<Line> = sequence {
        var offset = 0
        var fence: String? = null
        // PSI normalizes line endings to LF. Retain the offsets into the original block.
        for (line in comment.splitToSequence('\n')) {
            val prefix = decoration.find(line)?.value?.length ?: 0
            val text = line.substring(prefix)
            val marker = SourceDocumentation.fence.find(text)?.groupValues?.get(1)
            if (marker != null) {
                val opened = fence
                fence = if (opened == null) marker else if (marker.startsWith(opened)) null else opened
            } else if (fence == null) {
                yield(Line(text, offset + prefix))
            }
            offset += line.length + 1
        }
    }
}
