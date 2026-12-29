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
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.ParameterInformation
import slanglsp.SlangBundle
import slanglsp.editor.initializers.BraceInitializers
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.highlighting.CodeSpan
import slanglsp.highlighting.codeSpans
import slanglsp.highlighting.sliceSpans
import slanglsp.highlighting.sourceColors
import slanglsp.highlighting.syntaxHtml
import slanglsp.language.CallSite
import slanglsp.language.InitializerSite
import slanglsp.language.SlangLanguage
import slanglsp.language.argumentSiteAt
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.nativeclient.NativeSignatureRequests

/** Supplies Slang signature help to the IDE's standard Parameter Info action and popup. */
internal class CallParameterInfo : ParameterInfoHandler<PsiElement, CallParameterInfo.Item>, DumbAware {
    data class Parameter(val range: TextRange?, val description: String?)
    data class Signature(
        val label: String,
        val parameters: List<Parameter>,
        val active: Int,
        val argumentList: TextRange? = null,
        val coloredParameters: List<String>? = null,
        val source: List<CodeSpan>? = null,
    ) {
        val activeParameter: Parameter? get() = parameters.getOrNull(active)
    }

    data class SignatureInput(val documentation: String, val parameters: List<ParameterInformation>)

    data class Style(
        val fullSignatures: Boolean,
        val colors: DocumentationColors.Revision,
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
        val deadline = TimeSource.Monotonic.markNow() + REQUEST_TIMEOUT_MS.milliseconds
        val state = when (val site = argumentSiteAt(context.file, context.offset)) {
            is CallSite -> {
                val presentation = signaturesAt(context, site, deadline) ?: return null
                State(presentation, site.openingOffset)
            }
            is InitializerSite -> {
                val slot = BraceInitializers.slot(site) ?: return null
                val initializerCall = slot.enclosingCall(context.file)
                val fields = if (initializerCall == null) initializerFields(context, slot, deadline)
                else argumentInitializerFields(context, initializerCall, slot.opening, deadline)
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
        val deadline = TimeSource.Monotonic.markNow() + REQUEST_TIMEOUT_MS.milliseconds
        state.presentation = signaturesAt(context, call, deadline, state.presentation) ?: return null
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

    private fun initializerFields(
        context: ParameterInfoContext,
        slot: BraceInitializers.Slot,
        deadline: ComparableTimeMark,
    ): List<BraceInitializers.Field>? {
        val type = slot.declaredType ?: return null
        BraceInitializers.localFields(context.file, slot)?.let { return it }
        val file = context.file.virtualFile ?: return null
        val target = uniqueDefinition(context.project, file, context.editor.document, type.offset, deadline) ?: return null
        return BraceInitializers.fieldsAtDeclaration(target.containingFile, target.textOffset, type.name)
    }

    private fun argumentInitializerFields(
        context: ParameterInfoContext,
        call: CallSite,
        brace: Int,
        deadline: ComparableTimeMark,
    ): List<BraceInitializers.Field>? {
        val file = context.file.virtualFile ?: return null
        val document = context.editor.document
        val project = context.project
        // A definition at the callee must be unambiguous. activeSignature alone can be a guess at an empty call.
        val callable = uniqueDefinition(project, file, document, call.calleeOffset, deadline) ?: return null
        val remaining = deadline.remainingMillis() ?: return null
        val help = project.service<NativeSignatureRequests>().inEditor(file, document, brace, remaining) ?: return null
        val signature = help.signatures.orEmpty().getOrNull(help.activeSignature ?: 0) ?: return null
        val parameter = signature.activeParameter ?: help.activeParameter ?: return null
        val type = SourceFunctionSignature.simpleParameterType(callable.containingFile, callable.textOffset, parameter) ?: return null
        val typeFile = type.containingFile.virtualFile ?: return null
        val typeDocument = PsiDocumentManager.getInstance(project).getDocument(type.containingFile) ?: return null
        val target = uniqueDefinition(project, typeFile, typeDocument, type.textOffset, deadline, verifyClosedFile = true)
            ?: return null
        return BraceInitializers.fieldsAtDeclaration(target.containingFile, target.textOffset, type.text)
    }

    private fun uniqueDefinition(
        project: Project,
        file: VirtualFile,
        document: Document,
        offset: Int,
        deadline: ComparableTimeMark,
        verifyClosedFile: Boolean = false,
    ): PsiElement? {
        val remaining = deadline.remainingMillis() ?: return null
        val requests = project.service<NativeNavigationRequests>()
        val candidates = requests.definitionsInEditor(file, document, offset, remaining).orEmpty().ifEmpty {
            // The live server does not answer queries in unopened modules.
            if (!verifyClosedFile) return null
            val retry = deadline.remainingMillis() ?: return null
            requests.definitionsInSnapshot(file, document, offset, retry).orEmpty()
        }
        return candidates.distinct().singleOrNull()?.let { NavigationTargets.toPsiElement(it, project) }
    }

    private fun signaturesAt(
        context: ParameterInfoContext,
        call: CallSite,
        deadline: ComparableTimeMark,
        previous: Presentation? = null,
    ): Presentation? {
        val file = context.file.virtualFile ?: return null
        val document = context.editor.document
        val project = context.project
        val requests = project.service<NativeSignatureRequests>()
        val signatureTimeout = deadline.remainingMillis() ?: return null
        val help = requests.inEditor(file, document, context.offset, signatureTimeout)
            ?.takeIf { !it.signatures.isNullOrEmpty() }
            ?: return null
        val activeIndex = (help.activeSignature ?: 0).takeIf { it in help.signatures.indices } ?: 0
        val ordered = listOf(help.signatures[activeIndex]) + help.signatures.filterIndexed { index, _ -> index != activeIndex }
        val style = Style(
            CodeInsightSettings.getInstance().SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO,
            service<DocumentationColors>().revision().copy(scheme = context.editor.colorsScheme),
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
                return@map if (previous.style == style) updated else updated.withCallStyle(style)
            }

            var docs = SourceDocumentation.parameterDescriptions(input.documentation)
            var source = old?.source
            if (previous == null && docs.isEmpty()) {
                val sourceDocs = if (help.signatures.size == 1) {
                    val element = uniqueDefinition(project, file, document, call.calleeOffset, deadline)
                    element?.let {
                        val range = SourceFunctionSignature.rangeAt(it)
                        if (range != null) {
                            val declaration = it.containingFile.viewProvider
                            val text = range.subSequence(declaration.contents).toString()
                            source = sourceColors(project, declaration.document, range.startOffset, text).spans
                        }
                        SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)?.parameterDescriptions()
                    }.orEmpty()
                } else {
                    emptyMap()
                }
                val remaining = deadline.remainingMillis()
                if (remaining != null && input.documentation.isNotBlank()) {
                    val enriched = BuiltinHoverDocumentation.enrich(project, input.documentation, remaining)
                    if (enriched != input.documentation) {
                        docs = SourceDocumentation.parameterDescriptions(enriched)
                    }
                }
                docs = sourceDocs + docs
            }
            val updated = describe(project, label, input.parameters, active, docs, old).copy(source = source)
            if (old != null && previous?.style == style &&
                updated.parameters.map(Parameter::range) == old.parameters.map(Parameter::range)) {
                updated.copy(argumentList = old.argumentList, coloredParameters = old.coloredParameters)
            } else {
                updated.withCallStyle(style)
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
    val style = CallParameterInfo.Style(
        false,
        service<DocumentationColors>().revision().copy(scheme = context.editor.colorsScheme),
    )
    val document = initializer.fields.first().file?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
    val spans = mutableListOf<CodeSpan>()
    val label = StringBuilder()
    fun append(text: String, offset: Int? = null) {
        label.append(text)
        spans += if (offset == null) codeSpans(text) else sourceColors(context.project, document, offset, text).spans
    }

    append("{ ")
    val parameters = initializer.fields.mapIndexed { index, field ->
        if (index > 0) append(", ")
        val start = label.length
        append(field.type, field.typeOffset)
        append(" ")
        append(field.name, field.nameOffset)
        CallParameterInfo.Parameter(TextRange(start, label.length), null)
    }
    append(" }")
    if (previous?.fields == initializer.fields && previous.style == style && previous.signatures.single().source == spans) {
        val signature = previous.signatures.single().copy(active = initializer.index)
        return CallParameterInfo.Presentation(listOf(signature), style, fields = initializer.fields)
    }

    val signature = CallParameterInfo.Signature(label.toString(), parameters, initializer.index, source = spans)
        .withSyntaxColors(style)
    return CallParameterInfo.Presentation(listOf(signature), style, fields = initializer.fields)
}

private fun CallParameterInfo.Signature.withCallStyle(style: CallParameterInfo.Style): CallParameterInfo.Signature =
    copy(
        argumentList = if (style.fullSignatures) null else CallablePreview.parameters(label),
        coloredParameters = null,
    ).withSyntaxColors(style)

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

private fun CallParameterInfo.Signature.withSyntaxColors(style: CallParameterInfo.Style): CallParameterInfo.Signature {
    val display = argumentList ?: TextRange(0, label.length)
    val ranges = parameters.map { it.range ?: return this }
    // Keep the original label when the server's parameter offsets cannot describe a comma-separated list.
    if (ranges.any { !display.contains(it) } || ranges.zipWithNext().any { (left, right) ->
            left.endOffset > right.startOffset || label.substring(left.endOffset, right.startOffset).trim() != ","
        }) {
        return this
    }

    val spans = signatureSpans(label, source)
    fun coloredFragment(start: Int, end: Int) = spans.sliceSpans(start, end).syntaxHtml(style.colors.scheme)

    if (ranges.isEmpty()) {
        return copy(coloredParameters = listOf(coloredFragment(display.startOffset, display.endOffset)))
    }

    val colored = ranges.mapIndexed { index, range ->
        val start = if (index == 0) display.startOffset else range.startOffset
        val end = if (index == ranges.lastIndex) display.endOffset else range.endOffset
        coloredFragment(start, end)
    }
    return copy(coloredParameters = colored)
}

/** slangd may reorder `float x` into `x: float`. Only transfer keys for unambiguous whole tokens. */
private fun signatureSpans(label: String, source: List<CodeSpan>?): List<CodeSpan> {
    if (source == null) return codeSpans(label)
    if (source.joinToString("") { it.text } == label) return source
    val tokens = codeSpans(label)
    val occurrences = tokens.groupingBy { it.text }.eachCount()
    val original = source.groupBy { it.text }
    return tokens.map { token ->
        if (occurrences[token.text] == 1) original[token.text]?.singleOrNull() ?: token else token
    }
}

private const val REQUEST_TIMEOUT_MS = 800

private fun ComparableTimeMark.remainingMillis(): Int? =
    (-elapsedNow()).inWholeMilliseconds.takeIf { it > 0 }?.toInt()

private val modernName = Regex("""^\s*([\p{L}_][\p{L}\p{N}_]*)\s*:(?!:)""")
private val trailingName = Regex("""\s([\p{L}_][\p{L}\p{N}_]*)\s*$""")

private fun parameterName(label: String): String? =
    modernName.find(label)?.groupValues?.get(1) ?: trailingName.find(
        label.substringBefore('=').substringBefore('[').substringBefore(':').trimEnd(),
    )?.groupValues?.get(1)

private fun escape(value: String): String = StringUtil.escapeXmlEntities(value)
