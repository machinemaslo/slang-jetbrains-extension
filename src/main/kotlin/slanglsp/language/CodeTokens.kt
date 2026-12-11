package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil

private val asciiIdentifier = Regex("[A-Za-z_][A-Za-z_0-9]*")

/** Source spelling only; callers decide whether keywords and built-in types are allowed. */
internal fun CharSequence.isAsciiIdentifier(): Boolean = asciiIdentifier.matches(this)

internal fun IElementType.isSlangIdentifierToken(): Boolean =
    this === SlangLexer.TYPE || this === SlangLexer.FUNCTION || this === SlangLexer.VARIABLE || this === SlangLexer.FIELD

internal data class CodeToken(val text: String, val start: Int, val type: IElementType) {
    val end: Int get() = start + text.length
    val isComment: Boolean get() = type === SlangLexer.COMMENT || type === SlangLexer.BLOCK_COMMENT
}

internal fun sourceTokens(
    text: CharSequence,
    includeComments: Boolean = false,
    startOffset: Int = 0,
    skipDirectiveBodies: Boolean = false,
): Sequence<CodeToken> = Sequence {
    val lexer = SlangLexer().apply { start(text, startOffset, text.length, 0) }
    generateSequence {
        var type = lexer.tokenType
        while (type != null) {
            ProgressManager.checkCanceled()
            val start = lexer.tokenStart
            val end = lexer.tokenEnd
            if (skipDirectiveBodies && type === SlangLexer.DIRECTIVE) {
                lexer.start(text, afterPreprocessorDirective(text, end), text.length, 0)
            } else {
                lexer.advance()
            }
            if (type.isSourceToken(includeComments)) {
                return@generateSequence CodeToken(text.subSequence(start, end).toString(), start, type)
            }
            type = lexer.tokenType
        }
        null
    }.iterator()
}

/** Keeps the directive token as a boundary without exposing its operands as source code. */
internal fun directiveAwareTokens(text: CharSequence): Sequence<CodeToken> =
    sourceTokens(text, skipDirectiveBodies = true).filter { it.text != "\uFEFF" }

internal inline fun forEachCodeToken(
    text: CharSequence,
    start: Int = 0,
    end: Int = text.length,
    includeComments: Boolean = false,
    consume: (IElementType, Int, Int) -> Unit,
) {
    val lexer = SlangLexer()
    lexer.start(text, start, end, 0)
    while (true) {
        ProgressManager.checkCanceled()
        val type = lexer.tokenType ?: return
        if (type.isSourceToken(includeComments)) {
            consume(type, lexer.tokenStart, lexer.tokenEnd)
        }
        lexer.advance()
    }
}

private fun IElementType.isSourceToken(includeComments: Boolean): Boolean =
    this !== TokenType.WHITE_SPACE && (includeComments || this !== SlangLexer.COMMENT && this !== SlangLexer.BLOCK_COMMENT)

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
