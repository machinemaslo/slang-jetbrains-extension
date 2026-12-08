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
        val signature = if (method) {
            SourceDeclarationSignature.at(name, range, serverSignature)
        } else {
            SourceDeclarationSignature.forVariable(name, range, serverSignature)
        }
        return Member(signature, owner, method)
    }

    fun constructor(name: PsiElement, serverSignature: String): HoverDefinition? {
        if (!name.textMatches("__init")) return null

        val owner = enclosingStruct(name) ?: return null
        val range = SourceFunctionSignature.rangeAt(name) ?: return null
        val signature = SourceDeclarationSignature.at(name, range, serverSignature)
        return HoverDefinition(
            signature.text,
            SlangBundle.message("documentation.constructor", signature.visibility),
            HoverDefinition.Name(signature.nameRange, SyntaxColors.METHOD),
            structOwner = owner,
        )
    }

    fun enclosingStruct(name: PsiElement, limit: Int = Int.MAX_VALUE): String? {
        var token = name.adjacentCodeToken(forward = false)
        repeat(limit) {
            val current = token ?: return null
            when (current.node.elementType) {
                SlangLexer.RBRACE -> {
                    token = current.matchingCodeDelimiter("}", "{", forward = false, limit = limit) ?: return null
                }
                SlangLexer.LBRACE -> return structName(current)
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
