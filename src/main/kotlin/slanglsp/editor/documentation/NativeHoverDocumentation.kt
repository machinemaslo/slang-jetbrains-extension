package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import org.eclipse.lsp4j.MarkupKind
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.server.BuiltinFiles
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.nativeclient.runningSlangClient

internal object NativeHoverDocumentation {
    private val logger = Logger.getInstance(NativeHoverDocumentation::class.java)

    data class Page(val html: String, val externalUrl: String? = null)

    fun html(file: PsiFile, offset: Int): String? = page(file, offset)?.html

    fun page(file: PsiFile, offset: Int): Page? {
        val project = file.project
        if (project.isDisposed) {
            return null
        }

        val virtualFile = file.virtualFile ?: return null
        val document = runReadActionBlocking {
            if (file.isValid) PsiDocumentManager.getInstance(project).getDocument(file) else null
        } ?: return null
        val stamp = document.modificationStamp
        val sizeExpression = runReadActionBlocking { if (file.isValid) VerifiedConstant.sizeExpressionAt(file, offset) else null }
        val hoverOffset = sizeExpression?.bindingOffset ?: offset
        val requests = project.service<NativeNavigationRequests>()
        val local = runReadActionBlocking {
            if (file.isValid && sizeExpression == null) SourceDocumentation.forDeclaration(file, hoverOffset) else null
        }
        val markup = await(requests.hover(virtualFile, document, hoverOffset))
        if (document.modificationStamp != stamp) {
            return null
        }

        val text = markup?.value.orEmpty()
        val markdown = markup?.kind == MarkupKind.MARKDOWN
        val enriched = if (markdown && local == null) BuiltinHoverDocumentation.enrich(project, text) else text
        val parts = HoverParts(enriched)
        val description = SourceDocumentation.normalizeHover(parts.description)
        val name = runReadActionBlocking {
            if (file.isValid) file.findElementAt(hoverOffset)?.takeIf(::isSlangIdentifier)?.text else null
        }
        val memberName = name?.takeIf { parts.hasMemberName(it) }
        val externalUrl = if (name != null && local == null && sizeExpression == null && markdown && parts.signature.isNotEmpty()) {
            ReferencePages.forBuiltin(name, parts.signature)?.takeIf {
                val location = parts.sourceLocation ?: return@takeIf false
                BuiltinFiles.moduleName(location) != null || BuiltinHoverDocumentation.builtinModuleAtLocation(location) != null
            }
        } else {
            null
        }
        val globalSignature = parts.bindingSignature("global")
        val localSignature = parts.bindingSignature("local")
        val roots = runningSlangClient(project)?.descriptor?.roots.orEmpty()
        val target = if (name != null && (parts.signature.isNotEmpty() || local == null && description.isBlank())) {
            val locations = await(requests.definitions(virtualFile, document, hoverOffset, verify = false)).orEmpty().distinct()
            val definitions = locations.mapNotNull { NavigationTargets.toPsiElement(it, project) }
            definitions.singleOrNull() ?: runReadActionBlocking {
                definitions.filter { candidate ->
                    if (!candidate.isValid) return@filter false
                    val candidateFile = candidate.containingFile
                    val line = candidateFile.virtualFile?.let { parts.definitionLine(it, roots) } ?: return@filter false
                    val candidateDocument = PsiDocumentManager.getInstance(project).getDocument(candidateFile) ?: return@filter false
                    candidate.textOffset in 0..candidateDocument.textLength &&
                        candidateDocument.getLineNumber(candidate.textOffset) == line
                }.singleOrNull()
            }
        } else {
            null
        }
        if (document.modificationStamp != stamp || project.isDisposed) {
            return null
        }

        val declaration = runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp) {
                return@runReadActionBlocking null
            }
            target?.takeIf { it.isValid } ?: name?.let {
                parts.definitionLine(virtualFile, roots)?.let { line ->
                    declarationOnLine(file, document, line, hoverOffset, it)
                }
            }
        }
        val localVariable = localSignature?.let { binding ->
            runReadActionBlocking {
                declaration?.takeIf { it.isValid }?.let {
                    SourceLocalVariable.at(it.containingFile, it.textOffset, binding.signature, binding.isValue)
                }
            }
        }
        val aggregate = localVariable?.aggregate
        val structTarget = aggregate?.takeIf { it.document.modificationStamp == it.stamp }?.let {
            val type = await(requests.definitions(it.file, it.document, it.typeOffset, verify = false))
                ?.distinct()?.singleOrNull()
            type?.let { NavigationTargets.toPsiElement(it, project) }
        }

        return runReadActionBlocking {
            if (document.modificationStamp != stamp || project.isDisposed || !file.isValid) {
                return@runReadActionBlocking null
            }
            val sourceTarget = declaration?.takeIf { it.isValid }
            val source = local?.body ?: sourceTarget?.let {
                SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)?.body
            }
            val member = if (memberName != null) {
                sourceTarget?.let {
                    SourceStructMember.at(it.containingFile, it.textOffset, parts.isFunction, parts.signature)
                } ?: SourceStructMember.at(file, offset, parts.isFunction, parts.signature)?.takeIf {
                    // slangd does not always return a definition on the declaration itself.
                    parts.hasMemberName(memberName, it.owner)
                }
            } else {
                null
            }
            val variable = globalSignature?.let { binding ->
                sourceTarget?.let {
                    SourceGlobalVariable.at(it.containingFile, it.textOffset, binding.signature, binding.isValue)
                }
            }
            val localPresentation = if (aggregate != null && structTarget != null &&
                aggregate.document.modificationStamp == aggregate.stamp
            ) {
                val value = aggregate.valueAt(structTarget) ?: localVariable.definition.constantValue
                localVariable.definition.copy(constantValue = value)
            } else {
                localVariable?.definition
            }
            val presentation = member?.presentation() ?: variable ?: localPresentation ?: if (parts.isFunction) {
                val signature = sourceTarget?.let { SourceFunctionSignature.at(it.containingFile, it.textOffset) }
                    ?: local?.let { SourceFunctionSignature.at(file, hoverOffset) }
                    ?: parts.signature
                HoverDefinition(signature, SlangBundle.message("documentation.function"))
            } else {
                val sourceSignature = sourceTarget?.let {
                    SourceSymbolSignature.at(it.containingFile, it.textOffset, parts.signature)
                } ?: file.findElementAt(hoverOffset)?.takeIf { it.textMatches("__init") }?.let {
                    SourceFunctionSignature.at(file, hoverOffset)
                }
                HoverDefinition(sourceSignature ?: parts.signature)
            }
            if (sizeExpression != null) {
                val size = presentation.constantValue?.takeIf { it.all(Char::isDigit) } ?: return@runReadActionBlocking null
                return@runReadActionBlocking Page(HoverDefinition(sizeExpression.text, constantSize = size).render(project).toString())
            }

            buildString {
                if (presentation.signature.isNotEmpty()) {
                    append(presentation.render(project))
                }
                if (source != null || markdown) {
                    append(SourceDocumentation.render(project, source ?: description, escapeHtml = source != null))
                    if (source != null && parts.overloadNote != null) {
                        append(DocumentationMarkup.CONTENT_ELEMENT.addText(parts.overloadNote))
                    }
                } else if (text.isNotBlank()) {
                    val prose = text.lineSequence().joinToString("<br>") { HtmlChunk.text(it).toString() }
                    append(DocumentationMarkup.CONTENT_ELEMENT.child(HtmlChunk.raw(prose)))
                }
                val fileName = parts.fileName ?: virtualFile.name.takeIf { local != null }
                if (fileName != null) {
                    append(DocumentationMarkup.BOTTOM_ELEMENT.child(HtmlChunk.tag("code").addText(fileName)))
                }
            }.takeIf { it.isNotBlank() }?.let { Page(it, externalUrl) }
        }
    }

    private fun declarationOnLine(file: PsiFile, document: Document, line: Int, hoverOffset: Int, name: String): PsiElement? {
        if (line !in 0..<document.lineCount) {
            return null
        }

        val end = document.getLineEndOffset(line)
        val start = document.getLineStartOffset(line)
        if (hoverOffset in start..<end) {
            file.findElementAt(hoverOffset)?.takeIf { it.textMatches(name) }?.let { return it }
        }
        var token = file.findElementAt(start)
        var match: PsiElement? = null
        while (token != null && token.textOffset < end) {
            if (token.textMatches(name) && isSlangIdentifier(token)) {
                if (match != null) {
                    return null
                }
                match = token
            }
            token = PsiTreeUtil.nextLeaf(token)
        }
        return match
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
        private val location = definitionFooter(rest)
        val sourceLocation = location?.groupValues?.get(1)
        val fileName = sourceLocation?.substringAfterLast('/')?.substringAfterLast('\\')
        val description = (location?.let { rest.removeRange(it.range) } ?: rest).trim()
        val overloadNote = location?.let { rest.substring(it.range.last + 1).trim().takeIf(String::isNotEmpty) }

        fun bindingSignature(scope: String): Binding? {
            val variable = "($scope variable) "
            val value = "($scope value) "
            return when {
                signature.startsWith(variable) -> Binding(signature.removePrefix(variable), isValue = false)
                signature.startsWith(value) -> Binding(signature.removePrefix(value), isValue = true)
                else -> null
            }
        }

        fun hasMemberName(name: String, owner: String? = null): Boolean {
            val qualifier = owner?.let { """\b${Regex.escape(it)}(?:<.*>)?""" }.orEmpty()
            return Regex("""$qualifier\.${Regex.escape(name)}(?=$|[\s<(])""").containsMatchIn(signature)
        }

        fun definitionLine(file: VirtualFile, roots: Array<out VirtualFile>): Int? {
            val (path, sourceLine) = location?.destructured ?: return null
            val line = (sourceLine.toIntOrNull() ?: return null) - 1
            if (FileUtil.pathsEqual(path, file.path) || FileUtil.pathsEqual(path, file.canonicalPath)) {
                return line
            }

            // slangd shortens paths below an LSP workspace folder in the hover footer.
            val inWorkspace = roots.any { root ->
                FileUtil.pathsEqual(path, VfsUtilCore.getRelativePath(file, root))
            }
            return line.takeIf { inWorkspace }
        }
    }

    private data class Binding(val signature: String, val isValue: Boolean)

    private val SIGNATURE = Regex("""(?s)\A```[^\n]*\n(.*?)\n```""")
    private val FUNCTION = Regex("""\bfunc\s+""")
}
