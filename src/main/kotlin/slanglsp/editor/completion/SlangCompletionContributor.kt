package slanglsp.editor.completion

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.completion.InsertionContext
import com.intellij.codeInsight.lookup.AutoCompletionPolicy
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken

internal class SlangCompletionContributor : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val file = parameters.originalFile
        if (parameters.completionType != CompletionType.BASIC || file.fileType !== SlangFileType) {
            return
        }

        val visible = if (result.prefixMatcher.prefix.isNotEmpty() && canComplete(file, parameters.offset)) {
            hashSetOf<String>()
        } else {
            null
        }
        result.runRemainingContributors(parameters) { completion ->
            val element = completion.lookupElement
            visible?.addAll(element.allLookupStrings)
            val wrapped = CompletionLookupElement.wrap(element)
            result.passResult(if (wrapped === element) completion else completion.withLookupElement(wrapped))
        }
        if (visible == null) {
            return
        }
        val candidates = file.project.service<ModuleExportIndex>().matching(file, result.prefixMatcher, visible, parameters.editor)
        for (export in candidates) {
            val element = LookupElementBuilder.create(export, export.name)
                .withIcon(when (export.kind) {
                    ModuleExports.Kind.TYPE, ModuleExports.Kind.STRUCT -> AllIcons.Nodes.Class
                    ModuleExports.Kind.FUNCTION -> AllIcons.Nodes.Function
                    ModuleExports.Kind.VARIABLE -> AllIcons.Nodes.Variable
                })
                .withTailText(" " + SlangBundle.message("completion.declared.in.module", export.module), true)
                .withInsertHandler { context, selected ->
                    insertImport(context, export.module)
                    if (export.kind == ModuleExports.Kind.FUNCTION) {
                        insertCallParentheses(context, selected)
                    }
                }
            result.addElement(AutoCompletionPolicy.NEVER_AUTOCOMPLETE.applyPolicy(element))
        }
    }

    private fun canComplete(file: PsiFile, offset: Int): Boolean {
        val token = file.findElementAt(offset - 1)?.takeIf(::isSlangIdentifier) ?: return false
        val previous = token.adjacentCodeToken(forward = false) ?: return true
        return previous.node.elementType !in setOf(SlangLexer.DOT, SlangLexer.DIRECTIVE) &&
            previous.text !in setOf("import", "module", "implementing", "__include") &&
            !(previous.textMatches(":") && previous.adjacentCodeToken(forward = false)?.textMatches(":") == true)
    }

    private fun insertImport(context: InsertionContext, module: String) {
        val document = context.document
        val text = document.charsSequence
        val offset = ModuleExports.importSite(text)?.takeIf { it.canImport(module) }?.offset ?: return
        val newline = if (offset > 0 && text[offset - 1] !in setOf('\n', '\uFEFF')) "\n" else ""
        document.insertString(offset, "${newline}import $module;\n")
    }
}
