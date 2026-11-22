package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import org.eclipse.lsp4j.MarkupKind
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.NativeNavigationRequests

internal object NativeHoverDocumentation {
    private val logger = Logger.getInstance(NativeHoverDocumentation::class.java)

    fun html(file: PsiFile, offset: Int): String? {
        val project = file.project
        if (project.isDisposed) {
            return null
        }

        val virtualFile = file.virtualFile ?: return null
        val document = runReadActionBlocking {
            if (file.isValid) PsiDocumentManager.getInstance(project).getDocument(file) else null
        } ?: return null
        val stamp = document.modificationStamp
        val requests = project.service<NativeNavigationRequests>()
        val local = runReadActionBlocking {
            if (file.isValid) SourceDocumentation.forDeclaration(file, offset) else null
        }
        val markup = await(requests.hover(virtualFile, document, offset))
        if (document.modificationStamp != stamp) {
            return null
        }

        val text = markup?.value.orEmpty()
        val markdown = markup?.kind == MarkupKind.MARKDOWN
        val enriched = if (markdown && local == null) BuiltinHoverDocumentation.enrich(project, text) else text
        val parts = HoverParts(enriched)
        val description = SourceDocumentation.normalizeHover(parts.description)
        val tagged = SourceDocumentation.hasTags(description)
        val target = if ((parts.isFunction || (local == null && (tagged || description.isBlank()))) && runReadActionBlocking {
            file.isValid && isSlangIdentifier(file.findElementAt(offset))
        }) {
            val definition = await(requests.definitions(virtualFile, document, offset, verify = false))?.distinct()?.singleOrNull()
            definition?.let { NavigationTargets.toPsiElement(it, project) }
        } else {
            null
        }
        if (document.modificationStamp != stamp || project.isDisposed) {
            return null
        }

        return runReadActionBlocking {
            val declaration = target?.takeIf { it.isValid }
            val source = local?.body ?: declaration?.let {
                SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)?.body
            }
            val signatureText = if (parts.isFunction) {
                declaration?.let { SourceFunctionSignature.at(it.containingFile, it.textOffset) }
                    ?: if (local != null || parts.isDefinedAt(virtualFile.path, document.getLineNumber(offset) + 1)) {
                        SourceFunctionSignature.at(file, offset) ?: parts.signature
                    } else {
                        parts.signature
                    }
            } else {
                parts.signature
            }
            fun convert(value: String): String =
                DocMarkdownToHtmlConverter.convert(project, value, SlangLanguage.INSTANCE)
            val html = when {
                source != null || tagged || (markdown && signatureText.isNotEmpty()) -> buildString {
                    if (signatureText.isNotEmpty()) {
                        val definition = DocumentationMarkup.DEFINITION_ELEMENT
                        val highlighted = HtmlSyntaxInfoUtil.appendHighlightedByLexerAndEncodedAsHtmlCodeSnippet(
                            StringBuilder(), project, SlangLanguage.INSTANCE, signatureText, 1f,
                        ).toString()
                        val signature = HtmlChunk.div()
                            .child(HtmlChunk.raw(highlighted.replace("\n", "<br>")))
                        if (parts.isFunction) {
                            append(definition.children(
                                HtmlChunk.tag("div").addText(SlangBundle.message("documentation.function")),
                                signature,
                            ))
                        } else {
                            append(definition.child(signature))
                        }
                    }
                    if (source != null || tagged) {
                        append(SourceDocumentation.render(project, source ?: description, escapeHtml = source != null))
                    } else if (parts.description.isNotEmpty()) {
                        append(DocumentationMarkup.CONTENT_ELEMENT.child(HtmlChunk.raw(convert(parts.description))))
                    }
                    val fileName = parts.fileName ?: virtualFile.name.takeIf { local != null }
                    if (fileName != null) {
                        append(DocumentationMarkup.BOTTOM_ELEMENT.child(HtmlChunk.tag("code").addText(fileName)))
                    }
                }
                enriched.isBlank() -> null
                markdown -> convert(enriched)
                else -> "<pre>${StringUtil.escapeXmlEntities(enriched)}</pre>"
            }
            html?.takeIf { it.isNotBlank() }?.let {
                withTooltipFont(it, EditorColorsManager.getInstance().globalScheme)
            }
        }
    }

    private fun <T : Any> await(request: CompletableFuture<T?>): T? {
        return try {
            AnalysisDeadline.await(request)
        } catch (unavailable: CompletionException) {
            logger.debug("Native hover unavailable", unavailable)
            null
        } finally {
            if (!request.isDone) {
                request.cancel(true)
            }
        }
    }

    private class HoverParts(markdown: String) {
        private val fence = SIGNATURE.find(markdown)
        val signature = fence?.groupValues?.get(1).orEmpty()
        val isFunction = signature.lineSequence().firstOrNull()?.let(FUNCTION::containsMatchIn) == true
        private val rest = markdown.substring(fence?.value?.length ?: 0).trim()
        private val location = LOCATION.find(rest)?.takeIf { it.range.last == rest.lastIndex }
        val fileName = location?.groupValues?.get(1)?.substringAfterLast('/')?.substringAfterLast('\\')
        val description = rest.removeSuffix(location?.value.orEmpty()).trim()

        fun isDefinedAt(path: String, line: Int): Boolean {
            val definition = location ?: return false
            return definition.groupValues[1].replace('\\', '/') == path.replace('\\', '/') &&
                definition.groupValues[2].toIntOrNull() == line
        }
    }

    private val SIGNATURE = Regex("""(?s)\A```[^\n]*\n(.*?)\n```""")
    private val FUNCTION = Regex("""\bfunc\s+""")
    private val LOCATION = Regex("""(?m)^Defined in (.+)\(([0-9]+)\)[ \t]*$""")
}
