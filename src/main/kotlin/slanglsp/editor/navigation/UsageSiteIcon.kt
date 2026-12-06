package slanglsp.editor.navigation

import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import javax.swing.Icon
import slanglsp.editor.documentation.SourceFunctionSignature
import slanglsp.editor.documentation.SourceStructMember
import slanglsp.language.NodeIcons
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.filePresentation
import slanglsp.language.generics.GenericDocuments
import slanglsp.language.matchingCodeDelimiter

/** Classifies the occurrence, independently of the declaration being searched. */
internal object UsageSiteIcon {
    fun at(file: PsiFile, offset: Int): Icon? {
        if (file.fileType !== SlangFileType) {
            return null
        }
        val occurrence = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return SlangFileType.icon
        return declarationIcon(occurrence) ?: when (occurrence.adjacentCodeToken()?.text) {
            "(" -> AllIcons.Nodes.Function
            else -> SlangFileType.icon
        }
    }

    private fun declarationIcon(occurrence: PsiElement): Icon? {
        val (start, end) = typeSpan(occurrence)
        val prefix = start.adjacentCodeToken(forward = false)
        val following = end.adjacentCodeToken()
        if (prefix?.textMatches(":") == true) {
            // Slang also supports `var value: Type` and `func f(value: Type)`.
            val name = prefix.adjacentCodeToken(forward = false)?.takeIf(::isSlangIdentifier) ?: return null
            return when {
                name.adjacentCodeToken(forward = false)?.text in namedVariables -> variableIcon(name)
                following?.text in parameterEndings && isParameter(name) -> AllIcons.Nodes.Parameter
                else -> null
            }
        }
        if (!startsType(prefix)) {
            return null
        }

        val name = following?.takeIf(::isSlangIdentifier) ?: return null
        val suffix = name.adjacentCodeToken()?.text
        return when (suffix) {
            in functionSuffixes if SourceFunctionSignature.rangeAt(name) != null ->
                if (filePresentation(name.containingFile).entryPoints.any { it.offset == name.textOffset }) {
                    NodeIcons.entryPoint
                } else {
                    AllIcons.Nodes.Function
                }
            in parameterEndings if isParameter(name) -> AllIcons.Nodes.Parameter
            in variableEndings -> variableIcon(name)
            else -> null
        }
    }

    private fun variableIcon(name: PsiElement): Icon =
        if (SourceStructMember.enclosingStruct(name, SCAN_LIMIT) != null) AllIcons.Nodes.Field else AllIcons.Nodes.Variable

    private fun startsType(previous: PsiElement?): Boolean {
        var prefix = previous
        while (prefix?.text in typeModifiers) {
            prefix = prefix.adjacentCodeToken(forward = false)
        }
        return prefix == null || prefix.text in declarationBoundaries || prefix.textMatches("]") ||
            prefix.node.elementType === SlangLexer.DIRECTIVE
    }

    private fun typeSpan(occurrence: PsiElement): Pair<PsiElement, PsiElement> {
        var start = occurrence
        var end = occurrence
        // A type argument can be part of a resource or variable declaration, e.g. ConstantBuffer<Material>.
        while (true) {
            val opener = enclosingOpening(start, "<", ">") ?: break
            val owner = opener.adjacentCodeToken(forward = false)?.takeIf(::isTypeName) ?: break
            val close = genericEnd(opener) ?: break
            if (close.textOffset <= end.textOffset) {
                break
            }
            start = owner
            end = close
        }
        // Qualified types and pointer/reference declarators are still one type at the use site.
        while (true) {
            val separator = start.adjacentCodeToken(forward = false)
            if (separator?.text != ".") {
                break
            }
            start = separator.adjacentCodeToken(forward = false)?.takeIf(::isTypeName) ?: break
        }
        while (true) {
            val next = end.adjacentCodeToken() ?: break
            end = when (next.text) {
                "<" -> genericEnd(next) ?: break
                "." -> next.adjacentCodeToken()?.takeIf(::isTypeName) ?: break
                "*", "&" -> next
                else -> break
            }
        }
        return start to end
    }

    private fun genericEnd(opening: PsiElement): PsiElement? {
        val context = service<GenericDocuments>().committed(opening.containingFile)
        if (!context.isOpening(context.tokenAt(opening.textOffset))) {
            return null
        }
        return opening.matchingCodeDelimiter("<", ">", limit = SCAN_LIMIT) { it.text in typeBoundaries }
    }

    private fun isParameter(name: PsiElement): Boolean {
        val opening = enclosingOpening(name, "(", ")") ?: return false
        val previous = opening.adjacentCodeToken(forward = false) ?: return false
        val function = if (previous.textMatches(">")) {
            previous.matchingCodeDelimiter(">", "<", forward = false, limit = SCAN_LIMIT)
                ?.adjacentCodeToken(forward = false)
        } else {
            previous
        } ?: return false
        val signature = SourceFunctionSignature.rangeAt(function) ?: return false
        return signature.containsOffset(name.textOffset)
    }

    private fun enclosingOpening(from: PsiElement, open: String, close: String): PsiElement? {
        var token = from
        var depth = 0
        repeat(SCAN_LIMIT) {
            token = token.adjacentCodeToken(forward = false) ?: return null
            if (token.node.elementType === SlangLexer.DIRECTIVE) return null
            when (token.text) {
                in statementBoundaries -> return null
                close -> depth++
                open -> if (depth-- == 0) return token
                in typeBoundaries if open == "<" -> return null
            }
        }
        return null
    }

    private fun isTypeName(element: PsiElement): Boolean =
        element.node.elementType === SlangLexer.BUILTIN_TYPE || isSlangIdentifier(element)

    private const val SCAN_LIMIT = 256
    private val statementBoundaries = setOf(";", "{", "}")
    private val typeBoundaries = statementBoundaries + setOf("=", "(", ")")
    private val declarationBoundaries = statementBoundaries + setOf("(", ",")
    private val functionSuffixes = setOf("(", "<")
    private val parameterEndings = setOf(")", ",", ":", "=", "[")
    private val variableEndings = setOf(";", ",", ":", "=", "[")
    private val namedVariables = setOf("let", "var")
    private val typeModifiers = setOf(
        "const", "static", "in", "out", "inout", "ref", "constref", "uniform", "varying", "groupshared",
        "volatile", "precise", "public", "private", "protected", "internal", "export", "extern",
    )
}
