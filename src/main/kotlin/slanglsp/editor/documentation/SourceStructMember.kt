package slanglsp.editor.documentation

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

internal object SourceStructMember {
    data class Member(
        val signature: SourceDeclarationSignature,
        val owner: String,
        val method: Boolean,
    ) {
        fun presentation(): HoverDefinition = HoverDefinition(
            signature.text,
            SlangBundle.message(if (method) "documentation.method" else "documentation.field", signature.visibility),
            HoverDefinition.Name(signature.nameRange, if (method) SyntaxColors.METHOD else SyntaxColors.FIELD),
            structOwner = owner,
        )
    }

    fun at(file: PsiFile, offset: Int, method: Boolean, serverSignature: String): Member? {
        val name = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        val owner = enclosingStruct(name) ?: return null
        val range = (if (method) SourceFunctionSignature.rangeAt(name) else variableDeclarationRange(name)) ?: return null
        return Member(SourceDeclarationSignature.at(name, range, serverSignature), owner, method)
    }

    private fun enclosingStruct(name: PsiElement): String? {
        var token = name.adjacentCodeToken(forward = false)
        while (token != null) {
            when (token.node.elementType) {
                SlangLexer.RBRACE -> {
                    token = token.matchingCodeDelimiter("}", "{", forward = false) ?: return null
                }
                SlangLexer.LBRACE -> return structName(token)
            }
            token = token.adjacentCodeToken(forward = false)
        }
        return null
    }

    private fun structName(opening: PsiElement): String? {
        var token = opening.adjacentCodeToken(forward = false)
        repeat(512) {
            val current = token ?: return null
            if (current.text in setOf(";", "{", "}")) {
                return null
            }
            if (current.textMatches("struct")) {
                return current.adjacentCodeToken()?.takeIf(::isSlangIdentifier)?.text
            }
            token = current.adjacentCodeToken(forward = false)
        }
        return null
    }
}
