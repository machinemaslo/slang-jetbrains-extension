package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

/** Reads source headers whose spelling (including aliases, defaults, and semantics) differs from slangd's hover. */
internal object SourceSymbolSignature {
    fun at(file: PsiFile, offset: Int, serverSignature: String): HoverDefinition? {
        if (file.virtualFile?.isInLocalFileSystem != true) {
            return null
        }
        val name = file.findElementAt(offset) ?: return null
        if (name.textMatches("__init")) {
            return SourceFunctionSignature.rangeAt(name)?.let { functionDefinition(name, it) }
        }
        if (!isSlangIdentifier(name)) {
            return null
        }

        val before = name.adjacentCodeToken(forward = false) ?: return null
        if (serverSignature.startsWith("(parameter) ")) {
            val range = parameter(name, before) ?: return null
            return SourceDeclarationSignature.at(name, range, serverSignature).parameter()
        }
        val (range, title) = when {
            serverSignature.startsWith("#define ") -> macro(name, before) to SlangBundle.message("documentation.macro")
            before.textMatches("namespace") -> header(name, before, headerEnds) to SlangBundle.message("documentation.namespace")
            before.text in nominalDeclarations -> header(name, before, headerEnds) to SlangBundle.message("documentation.type")
            before.textMatches("typealias") || typedef.containsMatchIn(serverSignature) && hasKeywordBefore(name, "typedef") ->
                header(name, before, aliasEnds) to SlangBundle.message("documentation.type")
            property.containsMatchIn(serverSignature) && hasKeywordBefore(name, "property") ->
                header(name, before, headerEnds) to SlangBundle.message("documentation.property")
            else -> enumCase(name, before) to SlangBundle.message("documentation.enum.case")
        }
        return range?.let { sourceDefinition(name, it, title) }
    }

    fun typeAnnotationEnd(type: PsiElement): PsiElement? =
        boundary(type, annotationEnds)?.adjacentCodeToken(forward = false)

    private fun header(name: PsiElement, prefix: PsiElement, ends: Set<String>): TextRange? {
        val start = declarationStart(prefix) ?: return null
        val end = boundary(name.adjacentCodeToken(), ends)?.adjacentCodeToken(forward = false) ?: return null
        return TextRange(start.textOffset, end.textRange.endOffset)
    }

    private fun hasKeywordBefore(name: PsiElement, keyword: String): Boolean {
        val start = declarationStart(name) ?: return false
        return generateSequence(start) { it.adjacentCodeToken() }
            .takeWhile { it.textOffset < name.textOffset }
            .any { it.textMatches(keyword) }
    }

    private fun parameter(name: PsiElement, before: PsiElement): TextRange? {
        val previous = boundary(before, parameterStarts, forward = false) ?: return null
        if (previous.text !in parameterSeparators) {
            return null
        }
        val start = previous.adjacentCodeToken() ?: return null
        val next = boundary(name.adjacentCodeToken(), parameterEnds) ?: return null
        if (!next.textMatches(",") && !next.textMatches(")")) {
            return null
        }
        val end = next.adjacentCodeToken(forward = false) ?: return null
        return TextRange(start.textOffset, end.textRange.endOffset)
    }

    private fun enumCase(name: PsiElement, before: PsiElement): TextRange? {
        val opening = boundary(before, blockBoundaries, forward = false)?.takeIf { it.textMatches("{") } ?: return null
        if (!hasKeywordBefore(opening, "enum") || before.text !in enumCaseStarts) {
            return null
        }
        val end = boundary(name.adjacentCodeToken(), enumCaseEnds)?.adjacentCodeToken(forward = false) ?: return null
        return TextRange(name.textOffset, end.textRange.endOffset)
    }

    private fun macro(name: PsiElement, before: PsiElement): TextRange? {
        if (!define.matches(before.text)) {
            return null
        }
        val file = name.containingFile
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        val source = file.viewProvider.contents
        val start = before.textOffset
        var line = document.getLineNumber(start)
        var end = document.getLineEndOffset(line)
        while (line + 1 < document.lineCount && source.getOrNull(end - 1) == '\\') {
            end = document.getLineEndOffset(++line)
        }
        return TextRange(start, end)
    }

    private fun boundary(first: PsiElement?, stops: Set<String>, forward: Boolean = true): PsiElement? {
        val delimiters = if (forward) openingDelimiters else closingDelimiters
        var token = first
        repeat(512) {
            val current = token ?: return null
            if (current.text in stops) {
                return current
            }
            val pair = delimiters[current.text]
            val last = pair?.let { current.matchingCodeDelimiter(current.text, it, forward, limit = 512) } ?: current
            token = last.adjacentCodeToken(forward)
        }
        return null
    }

    private val nominalDeclarations = setOf("struct", "class", "interface", "enum")
    private val headerEnds = setOf("{", ";")
    private val aliasEnds = setOf(";", "{", "}")
    private val annotationEnds = setOf("=", ",", ";", "{", "}", ")")
    private val parameterSeparators = setOf("(", ",")
    private val parameterStarts = parameterSeparators + setOf("{", "}", ";")
    private val parameterEnds = setOf(")", ",", "}", ";")
    private val blockBoundaries = setOf("{", "}", ";")
    private val enumCaseStarts = setOf("{", ",")
    private val enumCaseEnds = setOf(",", "}")
    private val openingDelimiters = mapOf("(" to ")", "[" to "]", "<" to ">", "{" to "}")
    private val closingDelimiters = openingDelimiters.entries.associate { (key, value) -> value to key }
    private val define = Regex("""#\s*define""")
    private val typedef = Regex("""\btypedef\s+""")
    private val property = Regex("""\bproperty\s+""")
}
