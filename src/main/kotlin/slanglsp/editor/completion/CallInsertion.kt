package slanglsp.editor.completion

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.InsertionContext
import com.intellij.codeInsight.completion.util.ParenthesesInsertHandler
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupElement

internal fun insertCallParentheses(context: InsertionContext, element: LookupElement) {
    if (context.completionChar == Lookup.NORMAL_SELECT_CHAR || context.completionChar == '(') {
        ParenthesesInsertHandler.WITH_PARAMETERS.handleInsert(context, element)
        val offset = context.editor.caretModel.offset
        if (offset > 0 && context.document.charsSequence[offset - 1] == '(') {
            AutoPopupController.getInstance(context.project).autoPopupParameterInfo(context.editor, null)
        }
    }
}
