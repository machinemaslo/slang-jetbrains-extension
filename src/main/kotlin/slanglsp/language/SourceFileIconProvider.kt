package slanglsp.language

import com.intellij.ide.IconProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import javax.swing.Icon

internal class SourceFileIconProvider : IconProvider(), DumbAware {
    override fun getIcon(element: PsiElement, flags: Int): Icon? {
        val file = element as? PsiFile ?: return null
        if (!ApplicationManager.getApplication().isReadAccessAllowed ||
            !file.isValid || file.fileType !== SlangFileType || SlangFileType.isHeader(file.virtualFile)
        ) {
            return null
        }

        return filePresentation(file).declarationKind?.let { declarationIcons.getValue(it) }
    }
}

private val declarationIcons by lazy {
    mapOf(
        DeclarationKind.ENTRY_POINT to NodeIcons.entryPointFile,
        DeclarationKind.STRUCT to NodeIcons.structFile,
        DeclarationKind.INTERFACE to NodeIcons.interfaceFile,
        DeclarationKind.ENUM to NodeIcons.enumFile,
        DeclarationKind.CLASS to NodeIcons.classFile,
    )
}
