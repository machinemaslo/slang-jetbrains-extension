package slanglsp.editor.documentation

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLexer

/** Read a declaration's header without translating it to the server's canonical signature syntax. */
internal object SourceFunctionSignature {
    fun at(file: PsiFile, offset: Int): String? {
        val name = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        val before = adjacent(name, forward = false) ?: return null
        if (!looksLikeDeclarationPrefix(before)) {
            return null
        }

        var opening = adjacent(name) ?: return null
        if (opening.textMatches("<")) {
            opening = balancedEnd(opening, "<", ">")?.let { adjacent(it) } ?: return null
        }
        if (!opening.textMatches("(")) {
            return null
        }
        val closing = balancedEnd(opening, "(", ")") ?: return null
        val suffix = adjacent(closing) ?: return null
        val end = if (suffix.textMatches("{") || suffix.textMatches(";")) {
            closing
        } else {
            if (suffix.text !in suffixStarts || (suffix.textMatches("-") && adjacent(suffix)?.textMatches(">") != true)) {
                return null
            }
            suffixEnd(closing, suffix) ?: return null
        }

        var start = before
        repeat(SCAN_LIMIT) {
            val previous = adjacent(start, forward = false)
            if (previous == null || previous.text in boundaries || previous.node.elementType === SlangLexer.DIRECTIVE) {
                val text = file.viewProvider.contents
                return text.subSequence(start.textRange.startOffset, end.textRange.endOffset).toString()
            }
            start = previous
        }
        return null
    }

    private fun looksLikeDeclarationPrefix(token: PsiElement): Boolean =
        token.text in typeEndings || token.node.elementType === SlangLexer.BUILTIN_TYPE || isSlangIdentifier(token)

    private fun suffixEnd(closing: PsiElement, suffix: PsiElement): PsiElement? {
        var previous = closing
        var token = suffix
        repeat(SCAN_LIMIT) {
            if (token.textMatches("{") || token.textMatches(";")) {
                return previous
            }
            if (token.node.elementType === SlangLexer.DIRECTIVE || token.textMatches("}")) {
                return null
            }
            previous = when (token.text) {
                "(" -> balancedEnd(token, "(", ")") ?: return null
                "[" -> balancedEnd(token, "[", "]") ?: return null
                else -> token
            }
            token = adjacent(previous) ?: return null
        }
        return null
    }

    private fun balancedEnd(opening: PsiElement, open: String, close: String): PsiElement? {
        var depth = 1
        var token = opening
        repeat(SCAN_LIMIT) {
            token = adjacent(token) ?: return null
            if (token.node.elementType === SlangLexer.DIRECTIVE) {
                return null
            }
            if (token.textMatches(open)) {
                depth++
            } else if (token.textMatches(close) && --depth == 0) {
                return token
            }
        }
        return null
    }

    private fun adjacent(token: PsiElement, forward: Boolean = true): PsiElement? {
        var current = if (forward) token.nextSibling else token.prevSibling
        while (current != null) {
            ProgressManager.checkCanceled()
            if (current.node.elementType !in trivia) {
                return current
            }
            current = if (forward) current.nextSibling else current.prevSibling
        }
        return null
    }

    private const val SCAN_LIMIT = 512
    private val trivia = setOf(TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT)
    private val boundaries = setOf(";", "{", "}")
    private val suffixStarts = setOf("-", "->", ":", "throws", "where")
    private val typeEndings = setOf("func", "void", ">", "*", "&")
}
