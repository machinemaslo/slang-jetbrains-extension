package slanglsp.editor.documentation

import com.intellij.model.Pointer
import com.intellij.openapi.util.TextRange
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import java.util.function.Supplier
import slanglsp.language.SlangLanguage

internal class NativeDocumentationTargetProvider : DocumentationTargetProvider {
    override fun documentationTargets(psiFile: PsiFile, offset: Int): List<DocumentationTarget> {
        if (psiFile.language !== SlangLanguage.INSTANCE) {
            return emptyList()
        }

        return listOfNotNull(targetAt(psiFile, offset))
    }

    private fun targetAt(file: PsiFile, offset: Int): Target? {
        val leaf = file.findElementAt(offset) ?: return null
        if (leaf.text.isBlank() || file.virtualFile?.isInLocalFileSystem != true) {
            return null
        }

        return Target(file, offset, leaf.text, shaderInterfaceDeclaration(leaf))
    }

    private inner class Target(
        private val file: PsiFile,
        private val offset: Int,
        private val label: String,
        private val declaration: ShaderInterfaceDeclaration?,
    ) : DocumentationTarget {
        override fun createPointer(): Pointer<out DocumentationTarget> {
            return Pointer.fileRangePointer(file, TextRange(offset, offset)) { restored, range ->
                targetAt(restored, range.startOffset)
            }
        }

        override fun computePresentation(): TargetPresentation {
            return TargetPresentation.builder(label).presentation()
        }

        override fun computeDocumentation(): DocumentationResult {
            if (declaration != null) {
                return DocumentationResult.documentation(declaration.html(file.project))
            }

            return DocumentationResult.asyncDocumentation(Supplier {
                NativeHoverDocumentation.page(file, offset)?.let { page ->
                    DocumentationResult.documentation(page.html).externalUrl(page.externalUrl)
                }
            })
        }
    }
}
