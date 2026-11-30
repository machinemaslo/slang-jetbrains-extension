package slanglsp.editor.documentation

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.hint.ParameterInfoControllerBase
import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.jsonrpc.messages.Either
import slanglsp.SlangBundle
import slanglsp.editor.initializers.BraceInitializers
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.CallSite
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.nativeclient.NativeSignatureRequests

/** Supplies Slang signature help to the IDE's standard Parameter Info action and popup. */
internal class CallParameterInfo : ParameterInfoHandler<PsiElement, CallParameterInfo.Item>, DumbAware {
    data class Parameter(val range: TextRange?, val description: String?, val initializerName: TextRange? = null)
    data class Signature(
        val label: String,
        val parameters: List<Parameter>,
        val active: Int,
        val argumentList: TextRange? = null,
        val coloredParameters: List<String>? = null,
    ) {
        val activeParameter: Parameter? get() = parameters.getOrNull(active)
    }

    class State(
        @Volatile var signatures: List<Signature>,
        val opening: Int,
        val initializer: BraceInitializers.Active? = null,
        val initializerCall: CallSite? = null,
    ) {
        val itemCount: Int
            get() {
                val current = signatures
                val hasDescription = current.any { signature -> signature.parameters.any { it.description != null } }
                return current.size + if (hasDescription) 1 else 0
            }

        fun items(): Array<Item> = Array(itemCount) { Item(this, it) }
    }

    data class Item(val state: State, val index: Int)

    override fun findElementForParameterInfo(context: CreateParameterInfoContext): PsiElement? {
        val slot = BraceInitializers.slotAt(context.file, context.offset)
        val initializerCall = slot?.enclosingCall(context.file)
        val initializer = slot?.let {
            val fields = if (initializerCall == null) initializerFields(context, it)
            else argumentInitializerFields(context, initializerCall, it.opening)
            it.withFields(fields)
        }
        val state = if (initializer == null) {
            val call = CallSite.at(context.file, context.offset) ?: return null
            val signatures = signaturesAt(context, call, findSourceDocumentation = true) ?: return null
            State(signatures, call.openingOffset)
        } else {
            State(listOf(initializerSignature(context, initializer)), initializer.opening, initializer, initializerCall)
        }
        context.itemsToShow = state.items()
        return context.file
    }

    override fun showParameterInfo(element: PsiElement, context: CreateParameterInfoContext) {
        val item = context.itemsToShow?.firstOrNull() as? Item ?: return
        context.showHint(element, item.state.opening, this)
    }

    override fun findElementForUpdatingParameterInfo(context: UpdateParameterInfoContext): PsiElement? {
        val state = (context.objectsToView.firstOrNull() as? Item)?.state ?: return null
        val previousInitializer = state.initializer
        if (previousInitializer != null) {
            val slot = BraceInitializers.slotAt(context.file, context.offset)?.takeIf {
                it.opening == context.parameterListStart && it.declaredType == previousInitializer.slot.declaredType &&
                    it.enclosingCall(context.file) == state.initializerCall
            } ?: return null
            val initializer = slot.withFields(
                BraceInitializers.localFields(context.file, slot) ?: previousInitializer.fields,
            ) ?: return null
            state.signatures = listOf(initializerSignature(context, initializer))
            return context.file
        }
        val call = CallSite.at(context.file, context.offset)?.takeIf { it.openingOffset == context.parameterListStart } ?: return null
        val signatures = signaturesAt(context, call, findSourceDocumentation = false) ?: return null
        val previous = state.signatures.associateBy { it.label }
        state.signatures = signatures.map { signature ->
            val old = previous[signature.label] ?: return@map signature
            signature.copy(parameters = signature.parameters.mapIndexed { index, parameter ->
                parameter.copy(description = parameter.description ?: old.parameters.getOrNull(index)?.description)
            })
        }
        return context.file
    }

    override fun processFoundElementForUpdatingParameterInfo(owner: PsiElement?, context: UpdateParameterInfoContext) {
        if (owner == null) return

        val items = context.objectsToView
        val state = (items.firstOrNull() as? Item)?.state ?: return
        if (items.size != state.itemCount) {
            // The IDE creates one panel per item; resize when slangd changes its overload list.
            ParameterInfoControllerBase.findControllerAtOffset(context.editor, context.parameterListStart)
                ?.setDescriptors(state.items())
        }
    }

    override fun updateParameterInfo(owner: PsiElement, context: UpdateParameterInfoContext) {
        val item = context.objectsToView.firstOrNull() as? Item ?: return
        val signatures = item.state.signatures
        context.setHighlightedParameter(item.takeIf { signatures.size > 1 })
        context.setCurrentParameter(signatures.first().active)
    }

    override fun updateUI(item: Item, context: ParameterInfoUIContext) {
        val signatures = item.state.signatures
        val signature = signatures.getOrNull(item.index)
        if (signature == null) {
            // Parameter Info has no documentation field; keep Markdown in its own row.
            val description = signatures.first().activeParameter?.description
            context.setUIComponentVisible(description != null)
            if (description != null) {
                context.setupRawUIComponentPresentation(description)
            }
            return
        }

        val coloredParameters = signature.coloredParameters
        if (coloredParameters != null) {
            val html = buildString {
                coloredParameters.forEachIndexed { index, parameter ->
                    if (index > 0) append(", ")
                    if (index == signature.active && signature.activeParameter != null) {
                        append("<b>").append(parameter).append("</b>")
                    } else {
                        append(parameter)
                    }
                }
            }
            context.setupRawUIComponentPresentation(html)
            return
        }

        val arguments = signature.argumentList
        val range = signature.activeParameter?.range
        val highlight = if (arguments == null) {
            range
        } else {
            range?.takeIf { arguments.contains(it) }?.shiftLeft(arguments.startOffset)
        }
        context.setupUIComponentPresentation(
            arguments?.substring(signature.label) ?: signature.label,
            highlight?.startOffset ?: -1,
            highlight?.endOffset ?: -1,
            false,
            false,
            false,
            context.defaultParameterColor,
        )
    }

    private fun initializerFields(context: ParameterInfoContext, slot: BraceInitializers.Slot): List<BraceInitializers.Field>? {
        val type = slot.declaredType ?: return null
        BraceInitializers.localFields(context.file, slot)?.let { return it }
        val file = context.file.virtualFile ?: return null
        val target = uniqueDefinition(context.project, file, context.editor.document, type.offset) ?: return null
        return BraceInitializers.fieldsAtDeclaration(target.containingFile, target.textOffset, type.name)
    }

    private fun argumentInitializerFields(
        context: ParameterInfoContext,
        call: CallSite,
        brace: Int,
    ): List<BraceInitializers.Field>? {
        val file = context.file.virtualFile ?: return null
        val document = context.editor.document
        val project = context.project
        // A definition at the callee must be unambiguous. activeSignature alone can be a guess at an empty call.
        val callable = uniqueDefinition(project, file, document, call.calleeOffset) ?: return null
        val help = project.service<NativeSignatureRequests>().inEditor(file, document, brace, REQUEST_TIMEOUT_MS) ?: return null
        val signature = help.signatures.orEmpty().getOrNull(help.activeSignature ?: 0) ?: return null
        val parameter = signature.activeParameter ?: help.activeParameter ?: return null
        val type = SourceFunctionSignature.simpleParameterType(callable.containingFile, callable.textOffset, parameter) ?: return null
        val typeFile = type.containingFile.virtualFile ?: return null
        val typeDocument = PsiDocumentManager.getInstance(project).getDocument(type.containingFile) ?: return null
        val target = uniqueDefinition(project, typeFile, typeDocument, type.textOffset, verifyClosedFile = true)
            ?: return null
        return BraceInitializers.fieldsAtDeclaration(target.containingFile, target.textOffset, type.text)
    }

    private fun uniqueDefinition(
        project: Project,
        file: VirtualFile,
        document: Document,
        offset: Int,
        verifyClosedFile: Boolean = false,
    ): PsiElement? {
        val requests = project.service<NativeNavigationRequests>()
        val candidates = requests.definitionsInEditor(file, document, offset, REQUEST_TIMEOUT_MS).orEmpty().ifEmpty {
            // The live server does not answer queries in unopened modules.
            if (verifyClosedFile) {
                requests.definitionsInSnapshot(file, document, offset, REQUEST_TIMEOUT_MS).orEmpty()
            } else {
                emptyList()
            }
        }
        return candidates.distinct().singleOrNull()?.let { NavigationTargets.toPsiElement(it, project) }
    }

    private fun signaturesAt(
        context: ParameterInfoContext,
        call: CallSite,
        findSourceDocumentation: Boolean,
    ): List<Signature>? {
        val file = context.file.virtualFile ?: return null
        val document = context.editor.document
        val project = context.project
        val requests = project.service<NativeSignatureRequests>()
        fun request(offset: Int): SignatureHelp? =
            requests.inEditor(file, document, offset, REQUEST_TIMEOUT_MS)?.takeIf { it.signatures.isNotEmpty() }

        // slangd can miss a call at a position inside a partially typed argument.
        val argumentStart = call.argumentStartOffset
        val help = request(context.offset)
            ?: argumentStart.takeIf { it != context.offset }?.let(::request)
            ?: return null
        val activeIndex = (help.activeSignature ?: 0).takeIf { it in help.signatures.indices } ?: 0
        val ordered = listOf(help.signatures[activeIndex]) + help.signatures.filterIndexed { index, _ -> index != activeIndex }
        val showFullSignatures = CodeInsightSettings.getInstance().SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO
        val sourceDocs = if (findSourceDocumentation && help.signatures.size == 1 &&
            SourceDocumentation.parameterDescriptions(documentation(ordered.first().documentation)).isEmpty()
        ) {
            val element = uniqueDefinition(project, file, document, call.calleeOffset)
            val body = element?.let { SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)?.body }
            body?.let(SourceDocumentation::parameterDescriptions).orEmpty()
        } else {
            emptyMap()
        }
        return ordered.distinctBy { it.label }.map { signature ->
            val serverDocumentation = documentation(signature.documentation)
            val docs = SourceDocumentation.parameterDescriptions(serverDocumentation).ifEmpty {
                if (findSourceDocumentation && serverDocumentation.isNotBlank()) {
                    SourceDocumentation.parameterDescriptions(BuiltinHoverDocumentation.enrich(project, serverDocumentation))
                } else {
                    emptyMap()
                }
            }
            val described = describe(signature, signature.activeParameter ?: help.activeParameter ?: 0, sourceDocs + docs) { name, text ->
                val markdown = DocMarkdownToHtmlConverter.convert(project, escape(text), SlangLanguage.INSTANCE)
                if (name == null) markdown else {
                    val named = SlangBundle.message("documentation.parameter.description", "<b>${escape(name)}</b>", markdown.removePrefix("<p>"))
                    if (markdown.startsWith("<p>")) "<p>$named" else "<p>$named</p>"
                }
            }
            val arguments = if (showFullSignatures) null else CallablePreview.parameters(described.label)
            described.copy(argumentList = arguments).withSyntaxColors(project)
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

private fun initializerSignature(
    context: ParameterInfoContext,
    initializer: BraceInitializers.Active,
): CallParameterInfo.Signature {
    val label = StringBuilder("{ ")
    val parameters = initializer.fields.mapIndexed { index, field ->
        if (index > 0) {
            label.append(", ")
        }
        val start = label.length
        label.append(field.type).append(' ')
        val nameStart = label.length
        label.append(field.name)
        CallParameterInfo.Parameter(TextRange(start, label.length), null, TextRange(nameStart, label.length))
    }
    label.append(" }")
    // slangd classifies ordinary struct fields as variables, regardless of how their names are spelled.
    val variableStyle = context.editor.colorsScheme.getAttributes(SyntaxColors.VARIABLE)
    return CallParameterInfo.Signature(label.toString(), parameters, initializer.index)
        .withSyntaxColors(context.project, variableStyle)
}

private fun CallParameterInfo.Signature.withSyntaxColors(
    project: Project,
    variableStyle: TextAttributes? = null,
): CallParameterInfo.Signature {
    val display = argumentList ?: TextRange(0, label.length)
    val ranges = parameters.map { it.range ?: return this }
    // Keep the original label when the server's parameter offsets cannot describe a comma-separated list.
    if (ranges.any { !display.contains(it) } || ranges.zipWithNext().any { (left, right) ->
            left.endOffset > right.startOffset || label.substring(left.endOffset, right.startOffset).trim() != ","
        }) {
        return this
    }

    fun StringBuilder.appendSyntax(start: Int, end: Int) {
        HtmlSyntaxInfoUtil.appendHighlightedByLexerAndEncodedAsHtmlCodeSnippet(
            this, project, SlangLanguage.INSTANCE, label.substring(start, end), false, 1f,
        )
    }

    fun coloredFragment(start: Int, end: Int, initializerName: TextRange? = null): String =
        buildString {
            if (initializerName == null) {
                appendSyntax(start, end)
            } else {
                appendSyntax(start, initializerName.startOffset)
                val name = escape(initializerName.substring(label))
                if (variableStyle == null) {
                    append(name)
                } else {
                    HtmlSyntaxInfoUtil.appendStyledSpan(this, variableStyle, name, 1f)
                }
                appendSyntax(initializerName.endOffset, end)
            }
        }.replace("\n", "<br>")

    if (ranges.isEmpty()) {
        return copy(coloredParameters = listOf(coloredFragment(display.startOffset, display.endOffset)))
    }

    val colored = ranges.mapIndexed { index, range ->
        val start = if (index == 0) display.startOffset else range.startOffset
        val end = if (index == ranges.lastIndex) display.endOffset else range.endOffset
        coloredFragment(start, end, parameters[index].initializerName)
    }
    return copy(coloredParameters = colored)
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
