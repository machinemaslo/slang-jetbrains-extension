package slanglsp.language

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType

/** A syntactic call candidate in token-level PSI, including an unfinished argument list. */
internal data class CallSite(
    val openingOffset: Int,
    val calleeOffset: Int,
    val argumentStartOffset: Int,
) {
    companion object {
        fun at(file: PsiFile, offset: Int): CallSite? {
            if (file.language !== SlangLanguage.INSTANCE || offset <= 0) {
                return null
            }

            val closers = ArrayDeque<IElementType>()
            var separator: Int? = null
            var token = file.findElementAt(offset - 1)
            while (token != null) {
                when (token.node.elementType) {
                    SlangLexer.RPAREN -> closers.addLast(SlangLexer.LPAREN)
                    SlangLexer.RBRACKET -> closers.addLast(SlangLexer.LBRACKET)
                    SlangLexer.RBRACE -> closers.addLast(SlangLexer.LBRACE)
                    SlangLexer.LPAREN -> {
                        if (closers.isNotEmpty()) {
                            if (closers.removeLast() !== SlangLexer.LPAREN) {
                                return null
                            }
                        } else {
                            val callee = calleeBefore(token)
                            if (callee != null) {
                                val opening = token.textOffset
                                return CallSite(opening, callee.textOffset, (separator ?: opening) + 1)
                            }
                        }
                    }
                    SlangLexer.COMMA -> {
                        if (closers.isEmpty() && separator == null) {
                            separator = token.textOffset
                        }
                    }
                    SlangLexer.LBRACKET -> {
                        if (closers.isNotEmpty() && closers.removeLast() !== SlangLexer.LBRACKET) {
                            return null
                        }
                    }
                    SlangLexer.LBRACE -> {
                        if (closers.removeLastOrNull() !== SlangLexer.LBRACE) {
                            return null
                        }
                    }
                    SlangLexer.SEMICOLON -> {
                        if (closers.isEmpty()) {
                            return null
                        }
                    }
                }
                token = token.adjacentCodeToken(forward = false)
            }
            return null
        }

        private fun calleeBefore(opening: PsiElement): PsiElement? {
            var token = opening.adjacentCodeToken(forward = false) ?: return null
            if (token.textMatches(">")) {
                val genericOpening = token.matchingCodeDelimiter(">", "<", forward = false) {
                    it.textMatches(";") || it.textMatches("{") || it.textMatches("}")
                }
                token = genericOpening.adjacentCodeToken(forward = false) ?: return null
            }
            val type = token.node.elementType
            return token.takeIf { type.isSlangIdentifierToken() || type === SlangLexer.BUILTIN_TYPE }
        }
    }
}

/** First value after a call or brace initializer opener, ignoring trivia. */
internal fun firstArgumentOffset(file: PsiFile, opening: Int): Int? =
    file.findElementAt(opening)?.adjacentCodeToken()
        ?.takeUnless { it.node.elementType in argumentTerminators }?.textOffset

private val argumentTerminators = setOf(SlangLexer.RPAREN, SlangLexer.RBRACE, SlangLexer.COMMA)
