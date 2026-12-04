package slanglsp.editor.documentation

import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

/** Reads source headers whose spelling (including aliases, defaults, and semantics) differs from slangd's hover. */
internal object SourceSymbolSignature {
    fun at(file: PsiFile, offset: Int, serverSignature: String): String? {
        if (file.virtualFile?.isInLocalFileSystem != true) {
            return null
        }
        val name = file.findElementAt(offset) ?: return null
        if (name.textMatches("__init")) {
            return SourceFunctionSignature.at(file, offset)
        }
        if (!isSlangIdentifier(name)) {
            return null
        }

        val before = name.adjacentCodeToken(forward = false) ?: return null
        return when {
            serverSignature.startsWith("#define ") -> macro(name, before)
            serverSignature.startsWith("(parameter) ") -> parameter(name, before)
            before.text in nominalDeclarations -> header(name, before, headerEnds)
            before.textMatches("typealias") -> header(name, before, aliasEnds)
            typedef.containsMatchIn(serverSignature) && hasKeywordBefore(name, "typedef") -> header(name, before, aliasEnds)
            property.containsMatchIn(serverSignature) && hasKeywordBefore(name, "property") -> header(name, before, headerEnds)
            else -> enumCase(name, before)
        }
    }

    fun typeAnnotationEnd(type: PsiElement): PsiElement? =
        boundary(type, annotationEnds)?.adjacentCodeToken(forward = false)

    private fun header(name: PsiElement, prefix: PsiElement, ends: Set<String>): String? {
        val start = declarationStart(prefix) ?: return null
        val end = boundary(name.adjacentCodeToken(), ends)?.adjacentCodeToken(forward = false) ?: return null
        return sourceText(start, end)
    }

    private fun hasKeywordBefore(name: PsiElement, keyword: String): Boolean {
        val start = declarationStart(name) ?: return false
        return generateSequence(start) { it.adjacentCodeToken() }
            .takeWhile { it.textOffset < name.textOffset }
            .any { it.textMatches(keyword) }
    }

    private fun parameter(name: PsiElement, before: PsiElement): String? {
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
        return sourceText(start, end)
    }

    private fun enumCase(name: PsiElement, before: PsiElement): String? {
        val opening = boundary(before, blockBoundaries, forward = false)?.takeIf { it.textMatches("{") } ?: return null
        if (!hasKeywordBefore(opening, "enum") || before.text !in enumCaseStarts) {
            return null
        }
        val end = boundary(name.adjacentCodeToken(), enumCaseEnds)?.adjacentCodeToken(forward = false) ?: return null
        return sourceText(name, end)
    }

    private fun macro(name: PsiElement, before: PsiElement): String? {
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
        return source.subSequence(start, end).toString()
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

    private fun sourceText(start: PsiElement, end: PsiElement): String =
        start.containingFile.viewProvider.contents.subSequence(start.textOffset, end.textRange.endOffset).toString()

    private val nominalDeclarations = setOf("struct", "class", "interface", "enum", "namespace")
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
