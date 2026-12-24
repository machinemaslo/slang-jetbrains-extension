package slanglsp.editor.documentation

import slanglsp.gpu.connections.query.ResourceLinks
import com.intellij.model.Pointer
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.util.TextRange
import com.intellij.platform.backend.documentation.DocumentationContent
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import slanglsp.editor.navigation.gpu.possibleEndpoint
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken

internal class NativeDocumentationTargetProvider : DocumentationTargetProvider {
    override fun documentationTargets(psiFile: PsiFile, offset: Int): List<DocumentationTarget> {
        if (psiFile.language !== SlangLanguage.INSTANCE) {
            return emptyList()
        }

        return listOfNotNull(targetAt(psiFile, offset))
    }

    private fun targetAt(file: PsiFile, offset: Int): Target? {
        val leaf = file.findElementAt(offset) ?: return null
        val type = leaf.node.elementType
        val ordinaryOpening = type === SlangLexer.LPAREN &&
            leaf.adjacentCodeToken(forward = false)?.text !in callableDeclarationKeywords
        if (leaf.text.isBlank() || ordinaryOpening ||
            file.virtualFile?.isInLocalFileSystem != true
        ) {
            return null
        }

        val buffers = file.project.service<ResourceLinks>().observations(file.virtualFile?.path)?.buffers
        return Target(
            file, offset, leaf.text, shaderInterfaceDeclaration(leaf),
            possibleEndpoint(leaf) || buffers?.containsKey(leaf.textOffset) == true,
        )
    }

    private inner class Target(
        private val file: PsiFile,
        private val offset: Int,
        private val label: String,
        private val declaration: ShaderInterfaceDeclaration?,
        private val checkResources: Boolean,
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
            if (declaration != null && !checkResources) {
                return DocumentationResult.documentation(declaration.html(file.project))
            }
            return DocumentationResult.asyncDocumentation {
                val extra = if (!checkResources) "" else readAction {
                    resourceDocumentation(file, offset)
                }
                if (declaration != null) {
                    return@asyncDocumentation DocumentationResult.documentation(
                        readAction { declaration.html(file.project) } + extra,
                    )
                }
                val hover = withContext(Dispatchers.IO) {
                    coroutineToIndicator { NativeHoverDocumentation.prepare(file, offset) }
                } ?: return@asyncDocumentation extra.takeIf { it.isNotEmpty() }?.let { DocumentationResult.documentation(it) }

                val preview = hover.preview
                    ?: return@asyncDocumentation withContext(Dispatchers.IO) {
                        coroutineToIndicator { hover.finish() }
                    }?.let { DocumentationResult.documentation(it.html + extra).externalUrl(it.externalUrl) }
                        ?: extra.takeIf { it.isNotEmpty() }?.let { DocumentationResult.documentation(it) }
                DocumentationResult.documentation(preview.html + extra).externalUrl(preview.externalUrl).updates(flow {
                    val page = withContext(Dispatchers.IO) { coroutineToIndicator { hover.finish() } }
                    if (page != null && page.html != preview.html) emit(DocumentationContent.content(page.html + extra))
                })
            }
        }
    }
}

private val callableDeclarationKeywords = setOf("operator", "__init", "__subscript")
