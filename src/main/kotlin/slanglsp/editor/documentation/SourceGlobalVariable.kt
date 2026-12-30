package slanglsp.editor.documentation

import com.intellij.psi.PsiFile
import slanglsp.editor.navigation.isSlangIdentifier

internal object SourceGlobalVariable {
    fun at(file: PsiFile, offset: Int, serverSignature: String, isValue: Boolean): HoverDefinition? {
        val name = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        val range = variableDeclarationRange(name) ?: return null
        val signature = SourceDeclarationSignature.forVariable(name, range, serverSignature)
        return VerifiedConstant.enrich(signature.global(isValue), name, range, serverSignature)
    }
}
