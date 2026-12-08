package slanglsp.editor.documentation

import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.adjacentCodeToken

internal object SourceLocalVariable {
    data class Local(val definition: HoverDefinition, val aggregate: Aggregate?)

    data class Aggregate(
        val file: VirtualFile,
        val document: Document,
        val stamp: Long,
        val typeOffset: Int,
        val type: String,
        val values: List<String>,
    ) {
        fun valueAt(target: PsiElement): String? {
            if (!target.isValid) {
                return null
            }
            val declaration = target.containingFile.findElementAt(target.textOffset) ?: return null
            if (declaration.text != type ||
                declaration.adjacentCodeToken(forward = false)?.textMatches("struct") != true
            ) {
                return null
            }
            val opening = declaration.adjacentCodeToken()?.takeIf { it.textMatches("{") } ?: return null
            var token = opening.adjacentCodeToken()
            val fields = values.map { value ->
                if (token?.textMatches("float") != true) {
                    return null
                }
                val field = token.adjacentCodeToken()?.takeIf(::isSlangIdentifier) ?: return null
                val end = field.adjacentCodeToken()?.takeIf { it.textMatches(";") } ?: return null
                token = end.adjacentCodeToken()
                "${field.text}=$value"
            }
            return "$type{${fields.joinToString()}}".takeIf { token?.textMatches("}") == true }
        }
    }

    fun at(file: PsiFile, offset: Int, serverSignature: String, isValue: Boolean): Local? {
        val name = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        val range = variableDeclarationRange(name) ?: return null
        val initializer = initializerAt(name, range)
        val aggregate = initializer?.range?.let { aggregate(file, name, it) }
        val signature = SourceDeclarationSignature.forVariable(name, range, serverSignature, initializer)
        val definition = HoverDefinition(
            signature.text,
            SlangBundle.message(if (isValue) "documentation.local.value" else "documentation.local.variable"),
            HoverDefinition.Name(signature.nameRange, SyntaxColors.VARIABLE),
        )
        return Local(VerifiedConstant.enrich(definition, name, range, serverSignature), aggregate)
    }

    /** Only positional float literals in plain structs; do not infer constructor or conversion results. */
    private fun aggregate(file: PsiFile, name: PsiElement, braces: TextRange): Aggregate? {
        val source = file.viewProvider.contents
        if (source[braces.startOffset] != '{' || source[braces.endOffset - 1] != '}') return null
        val type = name.adjacentCodeToken(forward = false)?.takeIf(::isSlangIdentifier) ?: return null
        if (type.adjacentCodeToken(forward = false)?.textMatches("const") != true) {
            return null
        }
        val values = source.subSequence(braces.startOffset + 1, braces.endOffset - 1)
            .split(',').map { it.trim() }
        if (values.any { !floatLiteral.matches(it) }) {
            return null
        }
        val virtualFile = file.virtualFile ?: return null
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        return Aggregate(virtualFile, document, document.modificationStamp, type.textOffset, type.text, values)
    }

    private val floatLiteral = Regex("""[+-]?(?:[0-9]+\.[0-9]*|\.[0-9]+)""")
}
