package slanglsp.editor.documentation

import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

/** Read a declaration's header without translating it to the server's canonical signature syntax. */
internal object SourceFunctionSignature {
    fun at(file: PsiFile, offset: Int): String? {
        val name = file.findElementAt(offset)?.takeIf { isSlangIdentifier(it) || it.textMatches("__init") } ?: return null
        val range = rangeAt(name) ?: return null
        return range.subSequence(file.viewProvider.contents).toString()
    }

    fun rangeAt(name: PsiElement): TextRange? {
        val prefix = if (name.textMatches("__init")) {
            name
        } else {
            name.adjacentCodeToken(forward = false)?.takeIf(::looksLikeDeclarationPrefix) ?: return null
        }

        val opening = parameterList(name) ?: return null
        val closing = opening.balancedEnd("(", ")") ?: return null
        val suffix = closing.adjacentCodeToken() ?: return null
        val end = if (suffix.textMatches("{") || suffix.textMatches(";")) {
            closing
        } else {
            if (suffix.text !in suffixStarts || (suffix.textMatches("-") && suffix.adjacentCodeToken()?.textMatches(">") != true)) {
                return null
            }
            suffixEnd(closing, suffix) ?: return null
        }

        val start = declarationStart(prefix) ?: return null
        return TextRange(start.textRange.startOffset, end.textRange.endOffset)
    }

    /** A source type token for a plain parameter; don't infer the layout of aliases, generics or arrays. */
    fun simpleParameterType(file: PsiFile, offset: Int, index: Int): PsiElement? {
        val name = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        val opening = parameterList(name) ?: return null
        val prefix = mutableListOf<PsiElement>()
        var parameter = 0
        var defaultValue = false
        var token = opening.adjacentCodeToken()
        repeat(SCAN_LIMIT) {
            val current = token ?: return null
            when (current.text) {
                ")", "," -> {
                    if (parameter == index) {
                        return simpleType(prefix.dropWhile { it.text in parameterModifiers })
                    }
                    if (current.textMatches(")")) {
                        return null
                    }
                    parameter++
                    defaultValue = false
                }
                "=" -> defaultValue = true
                ";", "}" -> return null
                else -> {
                    if (parameter == index && !defaultValue) {
                        prefix.add(current)
                    }
                    val close = parameterDelimiters[current.text]
                    if (close != null) {
                        token = current.balancedEnd(current.text, close)?.adjacentCodeToken() ?: return null
                        return@repeat
                    }
                }
            }
            token = current.adjacentCodeToken()
        }
        return null
    }

    private fun simpleType(tokens: List<PsiElement>): PsiElement? = when {
        tokens.size == 2 && tokens.all(::isSlangIdentifier) -> tokens.first()
        tokens.size == 3 && tokens[1].textMatches(":") &&
            isSlangIdentifier(tokens.first()) && isSlangIdentifier(tokens.last()) -> tokens.last()
        else -> null
    }

    private fun parameterList(name: PsiElement): PsiElement? {
        val next = name.adjacentCodeToken() ?: return null
        val opening = if (next.textMatches("<")) next.balancedEnd("<", ">").adjacentCodeToken() else next
        return opening?.takeIf { it.textMatches("(") }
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
                "(" -> token.balancedEnd("(", ")") ?: return null
                "[" -> token.balancedEnd("[", "]") ?: return null
                else -> token
            }
            token = previous.adjacentCodeToken() ?: return null
        }
        return null
    }

    private fun PsiElement.balancedEnd(open: String, close: String): PsiElement? =
        matchingCodeDelimiter(open, close, limit = SCAN_LIMIT) {
            it.node.elementType === SlangLexer.DIRECTIVE
        }

    private const val SCAN_LIMIT = 512
    private val parameterDelimiters = mapOf("(" to ")", "[" to "]", "<" to ">", "{" to "}")
    private val parameterModifiers = setOf("const", "in", "uniform")
    private val suffixStarts = setOf("-", "->", ":", "throws", "where")
    private val typeEndings = setOf("func", "void", ">", "*", "&")
}

internal fun declarationStart(first: PsiElement): PsiElement? {
    val document = PsiDocumentManager.getInstance(first.project).getDocument(first.containingFile)
    var start = first
    var line = document?.getLineNumber(start.textOffset)
    repeat(512) {
        val previous = start.adjacentCodeToken(forward = false)
        if (previous == null || previous.text in declarationBoundaries || previous.node.elementType === SlangLexer.DIRECTIVE) {
            return start
        }
        if (document != null) {
            val previousLine = document.getLineNumber(previous.textOffset)
            if (previousLine != line && document.isDirectiveLine(previousLine)) {
                return start
            }
            line = previousLine
        }
        start = previous
    }
    return null
}

private fun Document.isDirectiveLine(line: Int): Boolean {
    val source = charsSequence
    var first = line
    while (first > 0 && source.getOrNull(getLineEndOffset(first - 1) - 1) == '\\') {
        first--
    }
    return source.subSequence(getLineStartOffset(first), getLineEndOffset(first)).trimStart().startsWith('#')
}

private val declarationBoundaries = setOf(";", "{", "}")
