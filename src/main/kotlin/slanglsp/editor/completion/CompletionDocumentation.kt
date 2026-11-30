package slanglsp.editor.completion

import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.model.Pointer
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.LookupElementDocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import slanglsp.editor.documentation.HoverDefinition
import slanglsp.editor.documentation.ReferencePages
import slanglsp.editor.documentation.SourceDocumentation
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.runningSlangClient

/** Provides Slang content to the IDE's automatic and explicit Quick Documentation. */
@Suppress("UnstableApiUsage") // The lookup-specific extension is experimental on the supported IDEs.
internal class CompletionDocumentation : LookupElementDocumentationTargetProvider {
    override fun documentationTarget(file: PsiFile, lookupElement: LookupElement, offset: Int): Target? {
        if (file.language !== SlangLanguage.INSTANCE) {
            return null
        }

        val project = file.project
        return when (val entry = lookupElement.`object`) {
            is CompletionItem -> {
                if (entry.kind == CompletionItemKind.Struct && !ReferencePages.isPublished(entry.label)) {
                    return null
                }
                Target(project, entry.label) { lspDocumentation(project, entry) }
            }
            is ModuleExports.Export -> {
                if (entry.kind == ModuleExports.Kind.STRUCT) {
                    return null
                }
                Target(project, entry.name) {
                    readAction {
                        if (project.isDisposed) {
                            return@readAction null
                        }
                        val definition = HoverDefinition(entry.signature).render(project)
                        val prose = entry.documentation?.let { SourceDocumentation.render(project, it) }.orEmpty()
                        Page(definition.toString() + prose)
                    }
                }
            }
            else -> null
        }
    }

    class Target(
        private val project: Project,
        private val name: String,
        val loadPage: suspend () -> Page?,
    ) : DocumentationTarget {
        override fun createPointer(): Pointer<out DocumentationTarget> = Pointer {
            takeUnless { project.isDisposed }
        }

        override fun computePresentation(): TargetPresentation = TargetPresentation.builder(name).presentation()

        override fun computeDocumentation(): DocumentationResult = DocumentationResult.asyncDocumentation {
            loadPage()?.let { DocumentationResult.documentation(it.html).externalUrl(it.externalUrl) }
        }
    }

    data class Page(val html: String, val externalUrl: String? = null)
}

private suspend fun lspDocumentation(project: Project, item: CompletionItem): CompletionDocumentation.Page? {
    val client = if (item.data != null) {
        readAction {
            runningSlangClient(project)?.takeIf {
                it.initializeResult?.capabilities?.completionProvider?.resolveProvider == true
            }
        }
    } else {
        null
    }
    val resolved = client?.sendRequest { it.textDocumentService.resolveCompletionItem(item) }

    return readAction {
        if (project.isDisposed) {
            return@readAction null
        }
        val html = completionDocumentationHtml(project, item, resolved) ?: return@readAction null
        val signature = resolved?.detail?.takeUnless(String::isBlank) ?: item.detail.orEmpty()
        val source = documentationText(resolved?.documentation).ifBlank { documentationText(item.documentation) }
        CompletionDocumentation.Page(html, ReferencePages.forCompletion(item.label, signature, source))
    }
}

internal fun completionDocumentationHtml(project: Project, item: CompletionItem, resolved: CompletionItem? = null): String? {
    val detail = resolved?.detail?.trim()?.takeIf(String::isNotEmpty)
        ?: item.detail?.trim()?.takeIf(String::isNotEmpty)
    val prose = description(project, resolved?.documentation).ifEmpty { description(project, item.documentation) }
    if (detail == null && prose.isEmpty()) {
        return null
    }

    return buildString {
        if (detail != null) {
            append(HoverDefinition(detail).render(project))
        }
        append(prose)
    }
}

private fun documentationText(documentation: Either<String, MarkupContent>?): String =
    if (documentation?.isRight == true) documentation.right?.value.orEmpty() else documentation?.left.orEmpty()

private fun description(project: Project, documentation: Either<String, MarkupContent>?): String {
    val markup = documentation?.takeIf { it.isRight }?.right
    val text = (markup?.value ?: documentation?.takeIf { it.isLeft }?.left)
        ?.takeUnless(String::isBlank) ?: return ""

    val html = if (markup?.kind == MarkupKind.MARKDOWN) {
        val normalized = SourceDocumentation.normalizeHover(text)
        if (SourceDocumentation.hasTags(normalized)) {
            return SourceDocumentation.render(project, normalized, escapeHtml = false)
        }
        DocMarkdownToHtmlConverter.convert(project, text, SlangLanguage.INSTANCE)
    } else {
        text.lineSequence().joinToString("<br>") { HtmlChunk.text(it).toString() }
    }
    return DocumentationMarkup.CONTENT_ELEMENT.child(HtmlChunk.raw(html)).toString()
}
