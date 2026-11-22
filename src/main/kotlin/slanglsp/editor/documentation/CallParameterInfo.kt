package slanglsp.editor.documentation

import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.jsonrpc.messages.Either
import slanglsp.SlangBundle
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.server.nativeclient.runningSlangClient

/** Supplies Slang signature help to the IDE's standard Parameter Info action and popup. */
internal class CallParameterInfo : ParameterInfoHandler<PsiElement, CallParameterInfo.State>, DumbAware {
    data class Parameter(val range: TextRange?, val description: String?)
    data class Signature(val label: String, val parameters: List<Parameter>, val active: Int)

    class State(@Volatile var signature: Signature, val opening: Int, val colors: EditorColorsScheme)

    override fun findElementForParameterInfo(context: CreateParameterInfoContext): PsiElement? {
        val call = callAt(context.file, context.offset) ?: return null
        val signature = signatureAt(context, call, findSourceDocumentation = true) ?: return null
        context.itemsToShow = arrayOf(State(signature, call.opening, context.editor.colorsScheme))
        return context.file
    }

    override fun showParameterInfo(element: PsiElement, context: CreateParameterInfoContext) {
        val state = context.itemsToShow?.firstOrNull() as? State ?: return
        context.showHint(element, state.opening, this)
    }

    override fun findElementForUpdatingParameterInfo(context: UpdateParameterInfoContext): PsiElement? {
        val state = context.objectsToView.firstOrNull() as? State ?: return null
        val call = callAt(context.file, context.offset)?.takeIf { it.opening == context.parameterListStart } ?: return null
        val signature = signatureAt(context, call, findSourceDocumentation = false) ?: return null
        val previous = state.signature
        state.signature = if (previous.label == signature.label) {
            signature.copy(parameters = signature.parameters.mapIndexed { index, parameter ->
                parameter.copy(description = parameter.description ?: previous.parameters.getOrNull(index)?.description)
            })
        } else {
            signature
        }
        return context.file
    }

    override fun updateParameterInfo(owner: PsiElement, context: UpdateParameterInfoContext) {
        val state = context.objectsToView.firstOrNull() as? State ?: return
        context.setCurrentParameter(state.signature.active)
    }

    override fun updateUI(state: State?, context: ParameterInfoUIContext) {
        val signature = state?.signature ?: return
        val active = signature.parameters.getOrNull(signature.active)
        val range = active?.range
        val label = signature.label
        val text = if (range == null) escape(label) else buildString {
            append(escape(label.substring(0, range.startOffset)))
            append("<b>").append(escape(range.substring(label))).append("</b>")
            append(escape(label.substring(range.endOffset)))
        }
        // Parameter Info supplies the HTML root. The signature and prose share one typeface.
        context.setupRawUIComponentPresentation(withTooltipFont("<div>$text</div>${active?.description.orEmpty()}", state.colors))
    }

    private fun signatureAt(
        context: ParameterInfoContext,
        call: Call,
        findSourceDocumentation: Boolean,
    ): Signature? {
        val file = context.file.virtualFile ?: return null
        val client = runningSlangClient(context.project)?.takeIf { it.descriptor.isSupportedFile(file) } ?: return null
        val document = context.editor.document
        val identifier = client.getDocumentIdentifier(file)
        val position = getLsp4jPosition(document, context.offset)
        val help = client.sendRequestSync(REQUEST_TIMEOUT_MS) {
            it.textDocumentService.signatureHelp(SignatureHelpParams(identifier, position))
        } ?: return null
        val signature = help.signatures.getOrNull(help.activeSignature ?: 0) ?: return null
        val project = context.project
        val serverDocumentation = documentation(signature.documentation)
        val docs = SourceDocumentation.parameterDescriptions(serverDocumentation).ifEmpty {
            if (findSourceDocumentation) {
                SourceDocumentation.parameterDescriptions(BuiltinHoverDocumentation.enrich(project, serverDocumentation))
            } else {
                emptyMap()
            }
        }
        val sourceDocs = if (findSourceDocumentation && docs.isEmpty() && help.signatures.size == 1) {
            val namePosition = getLsp4jPosition(document, call.name)
            val definitions = client.sendRequestSync(REQUEST_TIMEOUT_MS) {
                it.textDocumentService.definition(DefinitionParams(identifier, namePosition))
            }
            val targets = if (definitions?.isLeft == true) definitions.left else definitions?.right?.map {
                Location(it.targetUri, it.targetSelectionRange)
            }
            val element = targets?.distinct()?.singleOrNull()?.let { NavigationTargets.toPsiElement(it, project) }
            val body = element?.let { SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)?.body }
            body?.let(SourceDocumentation::parameterDescriptions).orEmpty()
        } else {
            emptyMap()
        }
        return describe(signature, signature.activeParameter ?: help.activeParameter ?: 0, sourceDocs + docs) { name, text ->
            val markdown = DocMarkdownToHtmlConverter.convert(project, escape(text), SlangLanguage.INSTANCE)
            if (name == null) markdown else {
                val named = SlangBundle.message("documentation.parameter.description", "<b>${escape(name)}</b>", markdown.removePrefix("<p>"))
                if (markdown.startsWith("<p>")) "<p>$named" else "<p>$named</p>"
            }
        }
    }

    private fun describe(
        signature: SignatureInformation,
        active: Int,
        docs: Map<String, String>,
        render: (String?, String) -> String,
    ): Signature {
        val label = signature.label
        var searchFrom = label.indexOf('(').coerceAtLeast(0)
        val parameters = signature.parameters.orEmpty().map { parameter ->
            val range = parameter.label?.let { part ->
                if (part.isRight) {
                    val start = part.right.first
                    val end = part.right.second
                    if (start >= 0 && end > start && end <= label.length) TextRange(start, end) else null
                } else {
                    val start = label.indexOf(part.left, searchFrom)
                    if (start >= 0) TextRange.from(start, part.left.length) else null
                }
            }
            if (range != null) {
                searchFrom = range.endOffset
            }
            val name = range?.substring(label)?.let(::parameterName)
            val description = documentation(parameter.documentation).takeIf { it.isNotBlank() } ?: docs[name]
            Parameter(range, description?.takeIf { it.isNotBlank() }?.let { render(name, it) })
        }
        return Signature(label, parameters, active)
    }
}

private const val REQUEST_TIMEOUT_MS = 800
private val modernName = Regex("""^\s*([\p{L}_][\p{L}\p{N}_]*)\s*:(?!:)""")
private val trailingName = Regex("""\s([\p{L}_][\p{L}\p{N}_]*)\s*$""")

private fun parameterName(label: String): String? =
    modernName.find(label)?.groupValues?.get(1) ?: trailingName.find(
        label.substringBefore('=').substringBefore('[').substringBefore(':').trimEnd(),
    )?.groupValues?.get(1)

private fun documentation(value: Either<String, MarkupContent>?): String =
    if (value?.isLeft == true) value.left.orEmpty() else value?.right?.value.orEmpty()

private fun escape(value: String): String = StringUtil.escapeXmlEntities(value)

private data class Call(val opening: Int, val name: Int)

/** Slang PSI is flat. Find the nearest call without counting delimiters in string/comment tokens. */
private fun callAt(file: PsiFile, offset: Int): Call? {
    if (!SourceDocumentation.isSlang(file) || offset <= 0) {
        return null
    }
    val closers = ArrayDeque<IElementType>()
    var token = file.findElementAt(offset - 1)
    while (token != null) {
        ProgressManager.checkCanceled()
        when (token.node.elementType) {
            SlangLexer.RPAREN -> closers.addLast(SlangLexer.LPAREN)
            SlangLexer.RBRACKET -> closers.addLast(SlangLexer.LBRACKET)
            SlangLexer.RBRACE -> closers.addLast(SlangLexer.LBRACE)
            SlangLexer.LPAREN -> {
                if (closers.isNotEmpty()) {
                    if (closers.removeLast() !== SlangLexer.LPAREN) return null
                } else {
                    val name = callNameBefore(token)
                    if (name != null) return Call(token.textOffset, name.textOffset)
                }
            }
            SlangLexer.LBRACKET -> if (closers.isNotEmpty() && closers.removeLast() !== SlangLexer.LBRACKET) return null
            SlangLexer.LBRACE ->
                if (closers.removeLastOrNull() !== token.node.elementType) return null
            SlangLexer.SEMICOLON -> if (closers.isEmpty()) return null
        }
        token = token.prevSibling
    }
    return null
}

private fun callNameBefore(opening: PsiElement): PsiElement? {
    fun previous(token: PsiElement): PsiElement? = generateSequence(token.prevSibling) { it.prevSibling }.firstOrNull {
        it.node.elementType !in setOf(TokenType.WHITE_SPACE, SlangLexer.BLOCK_COMMENT, SlangLexer.COMMENT)
    }
    var token = previous(opening) ?: return null
    if (token.textMatches(">")) {
        var depth = 1
        while (depth > 0) {
            ProgressManager.checkCanceled()
            token = previous(token) ?: return null
            when (token.text) {
                ">" -> depth++
                "<" -> depth--
                ";", "{", "}" -> return null
            }
        }
        token = previous(token) ?: return null
    }
    return token.takeIf { isSlangIdentifier(it) || it.node.elementType === SlangLexer.BUILTIN_TYPE }
}
