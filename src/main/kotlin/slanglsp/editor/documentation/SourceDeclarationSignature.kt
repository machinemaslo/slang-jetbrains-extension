package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

internal data class SourceDeclarationSignature(val text: String, val nameRange: TextRange, val visibility: Int) {
    companion object {
        fun at(name: PsiElement, range: TextRange, serverSignature: String): SourceDeclarationSignature {
            val file = name.containingFile
            val source = file.viewProvider.contents
            val visibility = accessModifier(file.findElementAt(range.startOffset), name.textOffset)
            val serverModifiers = serverSignature.splitToSequence(whitespace)
                .takeWhile { it in accessKinds || it == "static" }.toSet()
            val serverVisibility = accessKinds.indexOfFirst { it in serverModifiers } + 1
            val kind = visibility?.let { accessKinds.indexOf(it.text) + 1 } ?: serverVisibility
            val prefix = if (visibility == null) {
                source.subSequence(range.startOffset, name.textOffset).toString()
            } else {
                val start = visibility.textRange.startOffset
                val end = visibility.textRange.endOffset
                val resume = (end..<name.textOffset).firstOrNull { !source[it].isWhitespace() } ?: name.textOffset
                (source.subSequence(range.startOffset, start).toString() + source.subSequence(resume, name.textOffset)).trimStart()
            }
            return SourceDeclarationSignature(
                prefix + source.subSequence(name.textOffset, range.endOffset),
                TextRange.from(prefix.length, name.textLength),
                kind,
            )
        }

        private fun accessModifier(start: PsiElement?, name: Int): PsiElement? {
            var token = start
            while (token != null && token.textOffset < name) {
                if (token.textMatches("[")) {
                    token = token.matchingCodeDelimiter("[", "]", limit = 512)
                } else if (token.text in accessKinds) {
                    return token
                }
                token = token.adjacentCodeToken()
            }
            return null
        }

        // Order corresponds to the localized MessageFormat choices; 0 means unspecified.
        private val accessKinds = listOf("public", "private", "protected", "internal")
        private val whitespace = Regex("""\s+""")
    }
}

internal fun variableDeclarationRange(name: PsiElement): TextRange? {
    var end = variableDeclaratorEnd(name) ?: return null
    var next = end.adjacentCodeToken() ?: return null
    if (next.textMatches(":")) {
        val type = next.adjacentCodeToken()?.takeIf {
            isSlangIdentifier(it) || it.node.elementType === SlangLexer.BUILTIN_TYPE
        } ?: return null
        end = SourceSymbolSignature.typeAnnotationEnd(type) ?: return null
        next = end.adjacentCodeToken() ?: return null
    }
    if (next.text !in variableEndings) {
        return null
    }
    val before = name.adjacentCodeToken(forward = false) ?: return null
    val start = declarationStart(before) ?: return null
    return TextRange(start.textOffset, end.textRange.endOffset)
}

internal fun variableDeclaratorEnd(name: PsiElement): PsiElement? {
    val before = name.adjacentCodeToken(forward = false) ?: return null
    if (before.node.elementType !in variableTypeTokens && before.text !in variableTypeEndings) {
        return null
    }
    var end = name
    var next = end.adjacentCodeToken()
    while (next?.textMatches("[") == true) {
        end = next.matchingCodeDelimiter("[", "]", limit = 512) ?: return null
        next = end.adjacentCodeToken()
    }
    return end
}

private val variableTypeTokens = setOf(SlangLexer.BUILTIN_TYPE, SlangLexer.TYPE, SlangLexer.VARIABLE)
private val variableTypeEndings = setOf("let", "var", ">", "*", "&", "]")
private val variableEndings = setOf(";", "=", ",")
