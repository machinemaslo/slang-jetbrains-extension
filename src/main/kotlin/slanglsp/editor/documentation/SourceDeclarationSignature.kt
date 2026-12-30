package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

internal data class SourceDeclarationSignature(val text: String, val nameRange: TextRange, val visibility: Int) {
    fun global(isValue: Boolean) = HoverDefinition(
        text,
        SlangBundle.message(if (isValue) "documentation.global.value" else "documentation.global.variable", visibility),
        nameRange,
    )

    fun parameter() = HoverDefinition(text, SlangBundle.message("documentation.parameter"), nameRange)

    fun member(owner: String?, method: Boolean) = HoverDefinition(
        text,
        SlangBundle.message(if (method) "documentation.method" else "documentation.field", visibility),
        nameRange,
        structOwner = owner,
    )

    companion object {
        fun forVariable(
            name: PsiElement,
            range: TextRange,
            serverSignature: String,
            initializer: VariableInitializer? = initializerAt(name, range),
        ): SourceDeclarationSignature {
            val declaration = at(name, range, serverSignature)
            val before = name.adjacentCodeToken(forward = false)
            val inferredType = if (range.endOffset == name.textRange.endOffset && before?.text in inferredBindingKeywords) {
                inferredType(serverSignature, name.text)
            } else {
                null
            }
            val typed = declaration.text + inferredType?.let { " : $it" }.orEmpty()
            return declaration.copy(text = initializer?.appendTo(typed, name.containingFile.viewProvider.contents) ?: typed)
        }

        private fun inferredType(serverSignature: String, name: String): String? {
            val header = serverSignature.removePrefix("(field) ").substringBefore(" = ").trimEnd()
            val declarator = hoverDeclarator.find(header)?.takeIf { it.groupValues[1] == name } ?: return null
            return header.substring(0, declarator.range.first).replaceFirst(hoverModifiers, "").takeIf(String::isNotBlank)
        }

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
        private val inferredBindingKeywords = setOf("let", "var")
        private val hoverDeclarator = Regex("""\s+(?:[\p{L}\p{N}_]+(?:<.*>)?\.)*([\p{L}_][\p{L}\p{N}_]*)$""")
        private val hoverModifiers = Regex("""^(?:(?:public|private|protected|internal|static|const|uniform|volatile|groupshared|precise)\s+)+""")
    }
}

internal fun initializerAt(name: PsiElement, declaration: TextRange): VariableInitializer? =
    name.containingFile.findElementAt(declaration.endOffset - 1)?.let(VariableInitializer::after)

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
