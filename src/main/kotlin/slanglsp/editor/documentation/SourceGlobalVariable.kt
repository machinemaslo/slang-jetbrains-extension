package slanglsp.editor.documentation

import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier

internal object SourceGlobalVariable {
    fun at(file: PsiFile, offset: Int, serverSignature: String, isValue: Boolean): HoverDefinition? {
        val name = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        val range = variableDeclarationRange(name) ?: return null
        val signature = SourceDeclarationSignature.forVariable(name, range, serverSignature)
        val definition = HoverDefinition(
            signature.text,
            SlangBundle.message(if (isValue) "documentation.global.value" else "documentation.global.variable", signature.visibility),
            signature.nameRange,
        )
        return VerifiedConstant.enrich(definition, name, range, serverSignature)
    }
}
