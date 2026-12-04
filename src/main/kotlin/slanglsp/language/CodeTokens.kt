package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil

internal fun IElementType.isSlangIdentifierToken(): Boolean =
    this === SlangLexer.TYPE || this === SlangLexer.FUNCTION || this === SlangLexer.VARIABLE

internal fun PsiElement?.adjacentCodeToken(forward: Boolean = true): PsiElement? {
    var token = this ?: return null
    while (true) {
        ProgressManager.checkCanceled()
        token = (if (forward) PsiTreeUtil.nextLeaf(token) else PsiTreeUtil.prevLeaf(token)) ?: return null
        when (token.node.elementType) {
            TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT -> continue
            else -> return token
        }
    }
}

/** Returns the matching delimiter, not the following token. Callers choose their own scan boundaries. */
internal fun PsiElement.matchingCodeDelimiter(
    start: String,
    end: String,
    forward: Boolean = true,
    limit: Int = Int.MAX_VALUE,
    stopAt: (PsiElement) -> Boolean = { false },
): PsiElement? {
    if (!textMatches(start)) {
        return null
    }
    var depth = 1
    var token = this
    repeat(limit) {
        token = token.adjacentCodeToken(forward) ?: return null
        if (stopAt(token)) {
            return null
        }
        if (token.textMatches(start)) {
            depth++
        } else if (token.textMatches(end) && --depth == 0) {
            return token
        }
    }
    return null
}
