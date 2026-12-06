package slanglsp.editor.documentation

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.hint.ParameterInfoControllerBase
import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.ParameterInformation
import org.eclipse.lsp4j.SignatureHelp
import slanglsp.SlangBundle
import slanglsp.editor.initializers.BraceInitializers
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.highlighting.SyntaxColors
import slanglsp.language.CallSite
import slanglsp.language.InitializerSite
import slanglsp.language.SlangLanguage
import slanglsp.language.argumentSiteAt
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

    data class SignatureInput(val documentation: String, val parameters: List<ParameterInformation>)

    data class Style(
        val fullSignatures: Boolean,
        val colors: ParameterInfoColors.Revision,
        val fieldStyle: TextAttributes? = null,
    )

    class Presentation(
        val signatures: List<Signature>,
        val style: Style,
        val inputs: Map<String, SignatureInput> = emptyMap(),
        val fields: List<BraceInitializers.Field>? = null,
    ) {
        private val hasDescription = signatures.any { signature -> signature.parameters.any { it.description != null } }
        val itemCount = signatures.size + if (hasDescription) 1 else 0
    }

    class State(
        @Volatile var presentation: Presentation,
        val opening: Int,
        val initializer: BraceInitializers.Active? = null,
        val initializerCall: CallSite? = null,
    ) {
        fun items(): Array<Item> = Array(presentation.itemCount) { Item(this, it) }
    }

    data class Item(val state: State, val index: Int)

    override fun findElementForParameterInfo(context: CreateParameterInfoContext): PsiElement? {
        val state = when (val site = argumentSiteAt(context.file, context.offset)) {
            is CallSite -> {
                val presentation = signaturesAt(context, site) ?: return null
                State(presentation, site.openingOffset)
            }
            is InitializerSite -> {
                val slot = BraceInitializers.slot(site) ?: return null
                val initializerCall = slot.enclosingCall(context.file)
                val fields = if (initializerCall == null) initializerFields(context, slot)
                else argumentInitializerFields(context, initializerCall, slot.opening)
                val initializer = slot.withFields(fields) ?: return null
                State(initializerPresentation(context, initializer), initializer.opening, initializer, initializerCall)
            }
            null -> return null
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
            state.presentation = initializerPresentation(context, initializer, state.presentation)
            return context.file
        }
        val call = CallSite.at(context.file, context.offset)?.takeIf { it.openingOffset == context.parameterListStart } ?: return null
        state.presentation = signaturesAt(context, call, state.presentation) ?: return null
        return context.file
    }

    override fun processFoundElementForUpdatingParameterInfo(owner: PsiElement?, context: UpdateParameterInfoContext) {
        if (owner == null) return

        val items = context.objectsToView
        val state = (items.firstOrNull() as? Item)?.state ?: return
        if (items.size != state.presentation.itemCount) {
            // The IDE creates one panel per item; resize when slangd changes its overload list.
            ParameterInfoControllerBase.findControllerAtOffset(context.editor, context.parameterListStart)
                ?.setDescriptors(state.items())
        }
    }

    override fun updateParameterInfo(owner: PsiElement, context: UpdateParameterInfoContext) {
        val item = context.objectsToView.firstOrNull() as? Item ?: return
        val signatures = item.state.presentation.signatures
        context.setHighlightedParameter(item.takeIf { signatures.size > 1 })
        context.setCurrentParameter(signatures.first().active)
    }

    override fun updateUI(item: Item, context: ParameterInfoUIContext) {
        val signatures = item.state.presentation.signatures
        val signature = signatures.getOrNull(item.index)
        if (signature == null) {
            // Parameter Info has no documentation field; keep descriptions in their own row.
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
        previous: Presentation? = null,
    ): Presentation? {
        val file = context.file.virtualFile ?: return null
        val document = context.editor.document
        val project = context.project
        val requests = project.service<NativeSignatureRequests>()
        fun request(offset: Int): SignatureHelp? =
            requests.inEditor(file, document, offset, REQUEST_TIMEOUT_MS)?.takeIf { !it.signatures.isNullOrEmpty() }

        // slangd can miss a call at a position inside a partially typed argument.
        val argumentStart = call.argumentStartOffset
        val help = request(context.offset)
            ?: argumentStart.takeIf { it != context.offset }?.let(::request)
            ?: return null
        val activeIndex = (help.activeSignature ?: 0).takeIf { it in help.signatures.indices } ?: 0
        val ordered = listOf(help.signatures[activeIndex]) + help.signatures.filterIndexed { index, _ -> index != activeIndex }
        val style = Style(
            CodeInsightSettings.getInstance().SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO,
            service<ParameterInfoColors>().revision(),
        )
        val oldSignatures = previous?.signatures?.associateBy(Signature::label).orEmpty()
        val inputs = linkedMapOf<String, SignatureInput>()
        val signatures = ordered.distinctBy { it.label }.map { signature ->
            val label = signature.label
            val input = SignatureInput(signature.documentation.documentationText(), signature.parameters.orEmpty())
            inputs[label] = input
            val active = signature.activeParameter ?: help.activeParameter ?: 0
            val old = oldSignatures[label]
            if (old != null && previous?.style?.colors == style.colors && previous.inputs[label] == input) {
                val updated = old.copy(active = active)
                return@map if (previous.style == style) updated else updated.withCallStyle(project, style)
            }

            var docs = SourceDocumentation.parameterDescriptions(input.documentation)
            if (previous == null && docs.isEmpty()) {
                val sourceDocs = if (help.signatures.size == 1) {
                    val element = uniqueDefinition(project, file, document, call.calleeOffset)
                    element?.let {
                        SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)?.parameterDescriptions()
                    }.orEmpty()
                } else {
                    emptyMap()
                }
                if (input.documentation.isNotBlank()) {
                    val enriched = BuiltinHoverDocumentation.enrich(project, input.documentation)
                    if (enriched != input.documentation) {
                        docs = SourceDocumentation.parameterDescriptions(enriched)
                    }
                }
                docs = sourceDocs + docs
            }
            val updated = describe(project, label, input.parameters, active, docs, old)
            if (old != null && previous?.style == style &&
                updated.parameters.map(Parameter::range) == old.parameters.map(Parameter::range)) {
                updated.copy(argumentList = old.argumentList, coloredParameters = old.coloredParameters)
            } else {
                updated.withCallStyle(project, style)
            }
        }
        return Presentation(signatures, style, inputs)
    }

    private fun describe(
        project: Project,
        label: String,
        input: List<ParameterInformation>,
        active: Int,
        docs: Map<String, String>,
        previous: Signature?,
    ): Signature {
        var searchFrom = label.indexOf('(').coerceAtLeast(0)
        val parameters = input.mapIndexed { index, parameter ->
            val range = parameter.label?.let { part ->
                if (part.isRight) {
                    val start = part.right.first
                    val end = part.right.second
                    if (end in 0..label.length && start in 0..<end) TextRange(start, end) else null
                } else {
                    val start = label.indexOf(part.left, searchFrom)
                    if (start >= 0) TextRange.from(start, part.left.length) else null
                }
            }
            if (range != null) {
                searchFrom = range.endOffset
            }
            val name = range?.substring(label)?.let(::parameterName)
            val documentation = parameter.documentation
            val serverText = documentation.documentationText().takeUnless(String::isBlank)
            val description = serverText ?: docs[name]?.takeUnless(String::isBlank)
            val plaintext = serverText != null && documentation?.right?.kind == MarkupKind.PLAINTEXT
            val html = description?.let { renderDescription(project, name, it, plaintext) }
            // Some updates omit documentation supplied by the initial request or source lookup.
            Parameter(range, html ?: previous?.parameters?.getOrNull(index)?.description)
        }
        return Signature(label, parameters, active)
    }
}

private fun initializerPresentation(
    context: ParameterInfoContext,
    initializer: BraceInitializers.Active,
    previous: CallParameterInfo.Presentation? = null,
): CallParameterInfo.Presentation {
    // slangd classifies ordinary struct fields as variables, regardless of how their names are spelled.
    val style = CallParameterInfo.Style(
        false,
        service<ParameterInfoColors>().revision(),
        context.editor.colorsScheme.getAttributes(SyntaxColors.VARIABLE)?.clone(),
    )
    if (previous?.fields == initializer.fields && previous.style == style) {
        val signature = previous.signatures.single().copy(active = initializer.index)
        return CallParameterInfo.Presentation(listOf(signature), style, fields = initializer.fields)
    }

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
    val signature = CallParameterInfo.Signature(label.toString(), parameters, initializer.index)
        .withSyntaxColors(context.project, style.fieldStyle)
    return CallParameterInfo.Presentation(listOf(signature), style, fields = initializer.fields)
}

@Service
internal class ParameterInfoColors : Disposable {
    private val changes = SimpleModificationTracker()

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            EditorColorsManager.TOPIC,
            EditorColorsListener { changes.incModificationCount() },
        )
    }

    // The change event also covers edits to the active scheme. A switch may publish its event later on the EDT.
    fun revision(): Revision = Revision(EditorColorsManager.getInstance().globalScheme, changes.modificationCount)

    override fun dispose() = Unit

    data class Revision(val scheme: EditorColorsScheme, val changes: Long)
}

private fun CallParameterInfo.Signature.withCallStyle(project: Project, style: CallParameterInfo.Style): CallParameterInfo.Signature =
    copy(
        argumentList = if (style.fullSignatures) null else CallablePreview.parameters(label),
        coloredParameters = null,
    ).withSyntaxColors(project)

private fun renderDescription(project: Project, name: String?, text: String, plaintext: Boolean): String {
    val html = if (plaintext) {
        "<p>${renderPlainDocumentation(text)}</p>"
    } else {
        DocMarkdownToHtmlConverter.convert(project, escape(text), SlangLanguage.INSTANCE)
    }
    if (name == null) {
        return html
    }
    val named = SlangBundle.message("documentation.parameter.description", "<b>${escape(name)}</b>", html.removePrefix("<p>"))
    return if (html.startsWith("<p>")) "<p>$named" else "<p>$named</p>"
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

private fun escape(value: String): String = StringUtil.escapeXmlEntities(value)
