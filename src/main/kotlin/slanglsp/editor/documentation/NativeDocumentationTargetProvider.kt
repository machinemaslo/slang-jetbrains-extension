package slanglsp.editor.documentation

import com.intellij.model.Pointer
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationContent
import com.intellij.platform.backend.documentation.DocumentationLinkHandler
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.documentation.LinkResolveResult
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.CaptureCommand
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.imageRequest
import slanglsp.editor.navigation.gpu.inContext
import slanglsp.editor.navigation.gpu.navigate
import slanglsp.editor.navigation.gpu.openTexture
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.writer
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.renderdoc.TexturePreviews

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

        return Target(file, offset, leaf.text, shaderInterfaceDeclaration(leaf))
    }

    inner class Target(
        private val file: PsiFile,
        private val offset: Int,
        private val label: String,
        private val declaration: ShaderInterfaceDeclaration?,
    ) : DocumentationTarget {
        private fun choices(): List<CaptureChoice> {
            if (!file.isValid) return emptyList()
            val start = file.findElementAt(offset)?.textOffset ?: return emptyList()
            return captureChoices(file, start)
        }

        private fun List<CaptureChoice>.texture() = inContext(file.project).singleOrNull()
            ?.takeIf { it.supports(CaptureCommand.TEXTURE, true) }?.selectedPhase(file.project)

        fun link(url: String): LinkResolveResult? {
            val choice = choices().texture() ?: return null
            val project = file.project
            if (url != choice.link("inspect") && url != choice.link("writer")) return null
            val pointer = createPointer()
            return LinkResolveResult.asyncResult {
                val writer = if (url == choice.link("writer")) choice.writer() else null
                withContext(Dispatchers.EDT) {
                    if (writer != null) choice.navigate(project, writer)
                    else if (url == choice.link("inspect")) openTexture(project, choice)
                }
                readAction { pointer.dereference()?.let { LinkResolveResult.Async.resolvedTarget(it) } }
            }
        }

        override fun createPointer(): Pointer<out DocumentationTarget> {
            return Pointer.fileRangePointer(file, TextRange(offset, offset)) { restored, range ->
                targetAt(restored, range.startOffset)
            }
        }

        override fun computePresentation(): TargetPresentation {
            return TargetPresentation.builder(label).presentation()
        }

        override fun computeDocumentation(): DocumentationResult {
            val choices = choices()
            val project = file.project
            val extra = resourceDocumentation(choices.inContext(project, summarize = true))
            val choice = choices.texture()
            fun document(
                html: String, external: String? = null, finish: (suspend () -> String?)? = null,
            ): DocumentationResult.Documentation {
                val base = DocumentationResult.documentation(html + extra)
                val result = external?.let(base::externalUrl) ?: base
                if (finish == null && choice == null) return result
                return result.updates(flow {
                    val updated = finish?.invoke() ?: html
                    val body = updated + extra
                    if (updated != html) emit(DocumentationContent.content(body))
                    if (choice == null) return@flow
                    delay(300.milliseconds)
                    fun stillSelected(): Boolean {
                        if (project.isDisposed || !choice.current(project)) return false
                        val selected = choices.inContext(project).singleOrNull() ?: return false
                        return selected.site == choice.site && selected.selectedPhase(project).before == choice.before
                    }
                    if (!stillSelected()) return@flow
                    val item = choice.imageRequest(false)
                    val image = try {
                        project.service<TexturePreviews>().load(choice.site.path, choice.fragment.digest, listOf(item))[item]?.image
                    } catch (_: IOException) {
                        null
                    }
                    val writer = choice.writer()
                    if (!stillSelected()) return@flow
                    val content = buildString {
                        append(body)
                        if (image != null) append("<p><img src=\"slang-preview\"></p>")
                        append("<p><a href=\"${choice.link("inspect")}\">${message("gpu.action.texture")}</a> · #${item.event}")
                        if (writer != null) {
                            val name = StringUtil.escapeXmlEntities(writer.path.substringAfterLast('/'))
                            append(" · <a href=\"${choice.link("writer")}\">${message("vision.writer", name)}</a>")
                        }
                        append("</p>")
                    }
                    emit(DocumentationContent.content(content, if (image == null) emptyMap() else mapOf("slang-preview" to image)))
                })
            }
            if (declaration != null) {
                return document(declaration.html(project))
            }
            return DocumentationResult.asyncDocumentation {
                val hover = withContext(Dispatchers.IO) {
                    coroutineToIndicator { NativeHoverDocumentation.prepare(file, offset) }
                } ?: return@asyncDocumentation extra.takeIf { it.isNotEmpty() }?.let { document("") }

                val preview = hover.preview
                    ?: return@asyncDocumentation withContext(Dispatchers.IO) {
                        coroutineToIndicator { hover.finish() }
                    }?.let { document(it.html, it.externalUrl) }
                        ?: extra.takeIf { it.isNotEmpty() }?.let { document("") }
                document(preview.html, preview.externalUrl) {
                    withContext(Dispatchers.IO) { coroutineToIndicator { hover.finish() } }?.html
                }
            }
        }
    }
}

private fun CaptureChoice.link(action: String) = "slang-gpu:$action/${fragment.instance}/${site.event}/${site.ordinal}/$before"

internal class TextureDocumentationLinks : DocumentationLinkHandler {
    override fun resolveLink(target: DocumentationTarget, url: String): LinkResolveResult? {
        if (!url.startsWith("slang-gpu:")) return null
        return (target as? NativeDocumentationTargetProvider.Target)?.link(url)
    }
}

private val callableDeclarationKeywords = setOf("operator", "__init", "__subscript")
