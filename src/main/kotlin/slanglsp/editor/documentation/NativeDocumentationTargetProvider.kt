package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.model.Pointer
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.platform.backend.documentation.DocumentationContent
import com.intellij.platform.backend.documentation.DocumentationLinkHandler
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.documentation.LinkResolveResult
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import com.intellij.util.ui.ImageUtil
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.gpu.runtime.Inspection
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.imageRequest
import slanglsp.editor.navigation.gpu.navigate
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedWriter
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.renderdoc.TexturePreviews

// Adaptive Quick Documentation images bypass the legacy DocumentationContent image map.
private fun embeddedImage(image: BufferedImage): HtmlChunk.Element {
    val bytes = ByteArrayOutputStream()
    check(ImageIO.write(image, "png", bytes))
    val encoded = Base64.getEncoder().encodeToString(bytes.toByteArray())
    return HtmlChunk.tag("img").attr("src", "data:image/png;base64,$encoded")
}

private val sourceIcon by lazy {
    val icon = SlangFileType.icon
    IconLoader.toImage(icon)?.let {
        embeddedImage(ImageUtil.toBufferedImage(it))
            .attr("width", icon.iconWidth.toString()).attr("height", icon.iconHeight.toString())
    } ?: HtmlChunk.empty()
}

internal fun textureThumbnail(image: BufferedImage): HtmlChunk {
    // Keep the embedded PNG below JBHtmlPane's 50,000-character warning threshold.
    val scale = 96.0 / maxOf(image.width, image.height)
    val thumbnail = if (scale < 1) ImageUtil.toBufferedImage(ImageUtil.scaleImage(image, scale)) else image
    return embeddedImage(thumbnail)
}

internal fun documentationFooter(filename: String): HtmlChunk {
    // QuickDocHighlightingHelper enables inline code backgrounds in content, not in .bottom.
    val footer = DocumentationMarkup.CONTENT_ELEMENT
    val location = when {
        filename.endsWith(".slangh", true) -> footer.child(HtmlChunk.tag("icon").attr("src", "AllIcons.FileTypes.H"))
        filename.endsWith(".slang", true) -> footer.child(sourceIcon)
        else -> footer
    }
    return location.child(HtmlChunk.tag("code").addText(filename))
}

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

        private fun List<CaptureChoice>.texture() = singleOrNull()
            ?.takeIf { it.supports(Inspection.TEXTURE, true) }

        fun link(url: String): LinkResolveResult? {
            val project = file.project
            val available = choices()
            val pointer = createPointer()
            val choice = available.texture() ?: return null
            if (url != choice.link("writer")) return null
            return LinkResolveResult.asyncResult {
                val writer = withContext(Dispatchers.Default) { choice.verifiedWriter() }
                withContext(Dispatchers.EDT) {
                    if (project.isDisposed || !choice.current(project)) return@withContext
                    if (writer != null) choice.navigate(project, writer)
                }
                readAction { pointer.dereference()?.let { LinkResolveResult.Async.resolvedTarget(it) } }
            }
        }

        override fun createPointer(): Pointer<out DocumentationTarget> {
            return Pointer.fileRangePointer(file, TextRange(offset, offset)) { restored, range ->
                targetAt(restored, range.startOffset)
            }
        }

        override fun computePresentation() = TargetPresentation.builder(label).presentation()

        override fun computeDocumentation(): DocumentationResult {
            val name = file.name
            val project = file.project
            val choices = choices()
            val resource = resourceDocumentation(file, offset, choices)
            val texture = choices.texture()
            fun html(page: NativeHoverDocumentation.Page, actions: HtmlChunk = HtmlChunk.empty()) =
                page.html + resource + actions + documentationFooter(page.sourceName ?: name)

            fun document(
                initial: NativeHoverDocumentation.Page, finish: (suspend () -> NativeHoverDocumentation.Page?)? = null,
            ): DocumentationResult.Documentation {
                val base = DocumentationResult.documentation(html(initial))
                val result = initial.externalUrl?.let(base::externalUrl) ?: base
                if (finish == null && texture == null) return result
                return result.updates(flow {
                    val updated = finish?.invoke() ?: initial
                    if (updated != initial) emit(DocumentationContent.content(html(updated)))
                    if (texture == null) return@flow
                    delay(300.milliseconds)
                    fun stillSelected(): Boolean {
                        return !project.isDisposed && texture.current(project)
                    }
                    if (!stillSelected()) return@flow
                    val item = texture.imageRequest(false)
                    val image = try {
                        project.service<TexturePreviews>().load(texture.site.path, texture.fragment.digest, listOf(item))[item]?.image
                    } catch (_: IOException) {
                        null
                    }
                    val actions = withContext(Dispatchers.Default) { texture.actions(image) }
                    if (stillSelected()) emit(DocumentationContent.content(html(updated, actions)))
                })
            }
            if (declaration != null) {
                return document(NativeHoverDocumentation.Page(declaration.html(file.project)))
            }
            return DocumentationResult.asyncDocumentation {
                fun resourceOnly() = resource.takeIf { it.isNotEmpty() }?.let { document(NativeHoverDocumentation.Page("")) }
                val hover = withContext(Dispatchers.IO) {
                    coroutineToIndicator { NativeHoverDocumentation.prepare(file, offset) }
                } ?: return@asyncDocumentation resourceOnly()

                val preview = hover.preview
                    ?: return@asyncDocumentation withContext(Dispatchers.IO) {
                        coroutineToIndicator { hover.finish() }
                    }?.let { document(it) } ?: resourceOnly()
                document(preview) {
                    withContext(Dispatchers.IO) { coroutineToIndicator { hover.finish() } }
                }
            }
        }
    }
}

private fun CaptureChoice.link(action: String) = "slang-gpu:$action/${fragment.instance}/${site.event}/${site.ordinal}/$before"

private fun CaptureChoice.actions(image: BufferedImage?): HtmlChunk {
    var links = HtmlChunk.tag("td").attr("valign", "middle")
        .child(HtmlChunk.text(title()).bold())
    if (verifiedWriter() != null) {
        links = links.child(HtmlChunk.br()).child(HtmlChunk.link(link("writer"), message("gpu.nav.writers")))
    }
    var row = HtmlChunk.tag("tr")
    if (image != null) {
        row = row.child(HtmlChunk.tag("td").child(textureThumbnail(image)).child(HtmlChunk.raw("&nbsp;&nbsp;")))
    }
    return DocumentationMarkup.CONTENT_ELEMENT.child(HtmlChunk.tag("table").child(row.child(links)))
}

internal class ResourceDocumentationLinks : DocumentationLinkHandler {
    override fun resolveLink(target: DocumentationTarget, url: String): LinkResolveResult? {
        if (!url.startsWith("slang-gpu:")) return null
        return (target as? NativeDocumentationTargetProvider.Target)?.link(url)
    }
}

private val callableDeclarationKeywords = setOf("operator", "__init", "__subscript")
