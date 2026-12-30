package slanglsp.editor.documentation

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

internal object SourceStructMember {
    data class Member(
        val signature: SourceDeclarationSignature,
        val owner: String,
        val method: Boolean,
    ) {
        fun presentation(): HoverDefinition = signature.member(owner, method)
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
            signature.nameRange,
            structOwner = owner,
        )
    }

    sealed interface Scope {
        data object Global : Scope
        data class Field(val struct: String?) : Scope
    }

    fun enclosingStruct(name: PsiElement, limit: Int = Int.MAX_VALUE): String? =
        (scope(name, limit) as? Scope.Field)?.struct

    /** An unrecognized block may be a function body. Leave it to the language server. */
    fun scope(name: PsiElement, limit: Int): Scope? {
        var token = name.adjacentCodeToken(forward = false)
        repeat(limit) {
            val current = token ?: return Scope.Global
            when (current.node.elementType) {
                SlangLexer.RBRACE -> {
                    token = current.matchingCodeDelimiter("}", "{", forward = false, limit = limit) ?: return null
                }
                SlangLexer.LBRACE -> return blockScope(current)
            }
            token = token.adjacentCodeToken(forward = false)
        }
        return null
    }

    private fun blockScope(opening: PsiElement): Scope? {
        var token = opening.adjacentCodeToken(forward = false)
        repeat(512) {
            val current = token ?: return null
            when (current.text) {
                ";", "{", "}" -> return null
                "namespace" -> return Scope.Global
                "cbuffer", "tbuffer" -> return Scope.Field(null)
                "struct" -> return current.adjacentCodeToken()?.takeIf(::isSlangIdentifier)?.let { Scope.Field(it.text) }
            }
            token = current.adjacentCodeToken(forward = false)
        }
        return null
    }
}
