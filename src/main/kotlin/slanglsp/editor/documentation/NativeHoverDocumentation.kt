package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiTreeUtil
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.time.Duration.Companion.milliseconds
import org.eclipse.lsp4j.MarkupKind
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.EditorIncludeInputs
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderCompiler
import slanglsp.build.analysisSettings
import slanglsp.build.effectiveVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState
import slanglsp.editor.inspections.packing.BufferLayout
import slanglsp.editor.inspections.packing.PackingTarget
import slanglsp.editor.inspections.packing.PackingTypes
import slanglsp.editor.navigation.NavigationTargets
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.examples
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.validation.CompiledBufferLayout
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.TargetLayoutChange
import slanglsp.gpu.validation.bufferLayout
import slanglsp.gpu.validation.changes
import slanglsp.language.adjacentCodeToken
import slanglsp.language.directiveAwareTokens
import slanglsp.language.matchingCodeDelimiter
import slanglsp.settings.project.ProjectSettings
import slanglsp.server.BuiltinFiles
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.nativeclient.NativeSignatureRequests
import slanglsp.server.nativeclient.runningSlangClient

internal data class LayoutMember(val name: String?, val offset: Long, val size: Long, val alignment: Int = 1)

internal data class FieldLayout(val member: LayoutMember, val padding: Long, val context: String? = null)

internal data class LayoutDetails(
    val size: Long,
    val alignment: Int,
    val padding: Long,
    val members: List<LayoutMember>,
    val context: String? = null,
) {
    // Captures may only reflect a subset of the fields or include nested paths.
    fun agreesWithOffsets(offsets: Map<String, Long>): Boolean = members.all { member ->
        val offset = member.name?.let(offsets::get)
        offset == null || offset == member.offset
    }
}

private class StructLayouts(private val file: PsiFile) {
    private val source = layoutSource(file)
    private val records = source.records.associateBy { it.name.start }
    private val owners = buildMap {
        for ((start, record) in records) {
            for (member in record.members) put(member.offset, start)
        }
    }
    private val byName = source.records.groupBy { it.name.text }
    private val types by lazy { PackingTypes(listOf(source), PackingTarget.AUTO) }

    private fun localRecord(type: String) = byName[type]?.singleOrNull()?.takeIf { it.qualified == type }

    fun plainData(type: String): Boolean {
        val record = localRecord(type) ?: return false
        return record.members.isNotEmpty() && types.fields(record, BufferLayout.STD430) != null
    }

    fun payload(type: String, sources: LayoutSources): LayoutDetails? {
        val (owner, record) = sources.payload(file, type) ?: return null
        return layoutsFor(owner).describe(record.name.start, null, sources)
    }

    fun field(target: PsiElement, origin: VirtualFile?): FieldLayout? {
        val owner = owners[target.textOffset] ?: return null
        val declaration = target.containingFile.findElementAt(owner) ?: return null
        val layout = structLayoutDetails(declaration, origin) ?: return null
        val index = layout.members.indexOfFirst { it.name != null && target.textMatches(it.name) }
        if (index < 0) return null
        val padding = layout.members.getOrNull(index + 1)?.takeIf { it.name == null }?.size ?: 0L
        return FieldLayout(layout.members[index], padding, layout.context)
    }

    fun describe(offset: Int, stride: Long?, sources: LayoutSources): LayoutDetails? {
        var result: LayoutDetails? = null
        val record = sources.record(file, offset) ?: return null
        val names = record.members.map { file.findElementAt(it.offset)?.text ?: return null }
        val types = sources.types
        val layouts = types.layouts(types.key(record)).ifEmpty {
            if (types.hasBufferUse(record)) return null
            listOf(BufferLayout.STD430, BufferLayout.SCALAR)
        }
        val labels = mutableListOf<String>()
        val orders = mutableSetOf<Boolean>()
        for (layout in layouts) {
            val fields = types.fields(record, layout, orders)?.takeIf { it.isNotEmpty() } ?: return null
            val value = layout.record(fields)
            if (stride != null && value.stride != stride) continue
            val padding = value.extent.size - fields.sumOf { it.size }
            val members = buildList {
                var end = 0L
                for ((index, start) in value.offsets.withIndex()) {
                    if (start > end) add(LayoutMember(null, end, start - end))
                    add(LayoutMember(names[index], start, fields[index].size, fields[index].alignment))
                    end = start + fields[index].size
                }
                if (value.extent.size > end) add(LayoutMember(null, end, value.extent.size - end))
            }
            val details = LayoutDetails(value.extent.size, value.extent.alignment, padding, members)
            if (result != null && result != details) return null
            result = details
            labels.add(layout.label)
        }
        // The captured stride cannot identify the compiler's layout flag.
        if (stride != null) return result
        val label = labels.singleOrNull() ?: return result
        val matrix = orders.singleOrNull()?.let { if (it) "row_major" else "column_major" }
        return result?.copy(context = listOfNotNull(sources.output, label, matrix).joinToString(" · "))
    }
}

private fun layoutsFor(file: PsiFile): StructLayouts = CachedValuesManager.getCachedValue(file) {
    CachedValueProvider.Result.create(StructLayouts(file), file)
}

internal fun isPlainShaderData(type: PsiElement): Boolean =
    BufferLayout.STD430.numeric(type.text, rowMajor = false) != null ||
        type.containingFile.withinLayoutLimit() && layoutsFor(type.containingFile).plainData(type.text)

internal fun HoverDefinition.withLayout(target: PsiElement, origin: VirtualFile? = null): HoverDefinition {
    if (storage?.implicitEntry?.usesDefaultPushConstants(target.project) == false) return copy(storage = null)
    val file = target.containingFile
    if (!file.withinLayoutLimit()) return if (storage?.vulkanPush == true) copy(storage = null) else this
    val buffer = if ("StructuredBuffer" in signature) emittedBuffer(target) else null
    val payload = storage?.payload
    val definition = when {
        payload != null || storage?.vulkanPush == true -> {
            val sources = file.project.service<LayoutCache>().resolve(file, origin)
            copy(
                storage = if (storage.vulkanPush) storage.forOutput(sources?.output) else storage,
                layout = if (payload != null && sources != null) layoutsFor(file).payload(payload, sources) else null,
            )
        }
        structOwner != null && target.adjacentCodeToken()?.textMatches("(") != true ->
            copy(field = layoutsFor(target.containingFile).field(target, origin))
        else -> structLayoutDetails(target, origin)?.let { copy(layout = it) } ?: this
    }
    if (buffer == null) return definition
    return definition.copy(
        layout = definition.layout?.takeIf { it.size == buffer.stride && it.agreesWithOffsets(buffer.offsets) },
        details = definition.details + buffer.properties,
    )
}

private class EmittedBuffer(val stride: Long, val offsets: Map<String, Long>, val properties: List<ShaderProperty>)

/** Only the active build of a unique global in this translation unit can supply its emitted stride. */
private fun emittedBuffer(target: PsiElement): EmittedBuffer? {
    val project = target.project
    val validation = project.serviceIfCreated<ShaderValidation>() ?: return null
    val compiler = project.serviceIfCreated<ShaderCompiler>() ?: return null
    val file = target.containingFile
    val source = file.virtualFile ?: return null
    if (!ProjectTrust.isTrusted(project)) return null
    val active = ProjectSettings.getInstance(project).activeShaderVariant()
    val publication = validation.revision.value
    val dependencies = compiler.dependencyRevision
    val reports = validation.results(source)
    val report = reports.singleOrNull { it.target.file == source && it.variant == active } ?: return null
    if (report.state != ValidationState.PASSED) return null
    val resources = CachedValuesManager.getCachedValue(file) {
        val declarations = ShaderDeclarations(directiveAwareTokens(file.viewProvider.contents).toList())
        CachedValueProvider.Result.create(declarations, file)
    }
    val declaration = resources.unique(target.text) ?: return null
    if (declaration.offset != target.textOffset ||
        declaration.type != "StructuredBuffer" && declaration.type != "RWStructuredBuffer"
    ) return null

    fun currentLayout(build: ValidationReport): CompiledBufferLayout? {
        val evidence = compiler.currentEvidence(build.target, build.variant, build.result ?: return null) ?: return null
        return evidence.artifact.bufferLayout(declaration)
    }

    val layout = currentLayout(report) ?: return null
    val changes = layout.changes(
        report, reports,
        settings = { analysisSettings(project, effectiveVariant(project, it.target, it.variant)) },
        currentLayout = ::currentLayout,
    )
    val stride = layout.record.stride
    val properties = buildList {
        addAll(layout.properties(changes))
        val address = layout.address ?: return@buildList
        val peer = validation.linkedStage(report) ?: return@buildList
        val other = compiler.currentEvidence(peer.target, active, peer.result ?: return@buildList) ?: return@buildList
        val stage = (other.artifact as? PipelineArtifact.Spirv)?.module ?: return@buildList
        val peerStride = stage.bufferStride(address) ?: return@buildList
        // A common descriptor does not imply that the stages access the same bytes.
        if (peerStride != stride) {
            val label = SlangBundle.message("documentation.shader.peer.stride", peer.target.file.name, peer.target.entry)
            add(ShaderProperty(label, peerStride.toString(), bytes = true))
        }
    }
    if (validation.revision.value != publication || compiler.dependencyRevision != dependencies) return null
    return EmittedBuffer(stride, layout.record.offsets(), properties)
}

internal fun CompiledBufferLayout.properties(changes: List<TargetLayoutChange>): List<ShaderProperty> = buildList {
    fun stride(target: String, value: Long) {
        val label = SlangBundle.message("documentation.shader.target.stride", target)
        add(ShaderProperty(label, value.toString(), bytes = true))
    }

    fun offset(layout: CompiledBufferLayout, field: String) {
        val value = layout.record.fieldOffset(field) ?: return
        val label = SlangBundle.message("documentation.shader.target.offset", layout.target, field)
        add(ShaderProperty(label, value.toString(), bytes = true))
    }

    stride(target, record.stride)
    val shown = mutableSetOf<String>()
    for (peer in changes) {
        peer.change.stride?.let { stride(peer.layout.target, it) }
        val field = peer.change.field ?: continue
        if (shown.add(field)) offset(this@properties, field)
        offset(peer.layout, field)
    }
}

internal fun structLayoutDetails(target: PsiElement): LayoutDetails? = structLayoutDetails(target, null)

private fun structLayoutDetails(target: PsiElement, origin: VirtualFile?): LayoutDetails? {
    if (target.adjacentCodeToken(forward = false)?.textMatches("struct") != true) return null
    val file = target.containingFile
    if (!file.withinLayoutLimit()) return null
    val layouts = layoutsFor(file)
    val sources = file.project.service<LayoutCache>().resolve(file, origin) ?: return null
    if (sources.output != ShaderOutput.SPIRV.id) return layouts.describe(target.textOffset, null, sources)
    // Repeated draws can agree on stride while disagreeing on member offsets.
    val choices = captureChoices(file, target.textOffset).examples()
    var stride: Long? = null
    val offsets = mutableListOf<Map<String, Long>>()
    for (choice in choices) {
        val access = choice.access ?: continue
        val binding = choice.fragment.frame.shaders[access.shader]?.binding(access)
        if (binding != null && binding.offsets.isNotEmpty()) offsets.add(binding.offsets)
        val captured = binding?.stride?.takeIf { it > 0 } ?: access.stride.takeIf { it > 0 } ?: continue
        if (stride != null && stride != captured) return null
        stride = captured
    }
    val layout = layouts.describe(target.textOffset, stride, sources) ?: return null
    return layout.takeIf { offsets.all(it::agreesWithOffsets) }
}

internal object NativeHoverDocumentation {
    private val logger = Logger.getInstance(NativeHoverDocumentation::class.java)

    data class Page(
        val html: String, val externalUrl: String? = null, val reusable: Boolean = true, val sourceName: String? = null,
        val layoutSourcePath: String? = null,
        val bufferRevision: BufferRevision? = null,
    )

    class Hover(val preview: Page?, val finish: () -> Page?)

    private data class HoverSite(
        val document: Document,
        val stamp: Long,
        val offset: Int,
        val pageKey: HoverPages.Key?,
        val includes: EditorIncludeInputs.Selection?,
    )

    fun html(file: PsiFile, offset: Int): String? = page(file, offset)?.html

    fun page(file: PsiFile, offset: Int): Page? = prepare(file, offset)?.finish?.invoke()

    fun prepare(file: PsiFile, offset: Int): Hover? {
        val project = file.project
        if (project.isDisposed) {
            return null
        }

        val virtualFile = file.virtualFile ?: return null
        val client = runningSlangClient(project)
        val pages = client?.let { project.service<HoverPages>() }
        val includes = if (client != null && virtualFile.isInLocalFileSystem) project.service<EditorIncludeInputs>() else null
        val site = runReadActionBlocking {
            if (!file.isValid) return@runReadActionBlocking null

            val documents = PsiDocumentManager.getInstance(project)
            val document = documents.getDocument(file) ?: return@runReadActionBlocking null
            val leaf = file.findElementAt(offset)
            val tokenOffset = leaf?.textOffset ?: offset
            val inputs = includes?.select(virtualFile, document, forHover = true)
            val pageKey = if (client != null && pages != null && documents.isCommitted(document)) {
                pages.key(virtualFile, document, client, tokenOffset, inputs?.revision ?: 0L)
            } else {
                null
            }
            HoverSite(document, document.modificationStamp, tokenOffset, pageKey, inputs)
        } ?: return null
        val (document, stamp, tokenOffset, pageKey) = site

        fun current(forReuse: Boolean = false): Boolean = runReadActionBlocking {
            if (project.isDisposed || !file.isValid || document.modificationStamp != stamp) return@runReadActionBlocking false
            if (includes?.revision(virtualFile) != site.includes?.revision) return@runReadActionBlocking false
            if (pageKey == null || pages == null) return@runReadActionBlocking true
            if (runningSlangClient(project) !== client) return@runReadActionBlocking false

            val input = pageKey.markup
            val now = pages.key(virtualFile, document, input.source.client, tokenOffset, input.includes)
            // Unrelated VFS changes retire cached pages without discarding the current reply.
            if (forReuse) pageKey == now else pageKey.matchesSourceInputs(now)
        }
        val cachePresentation = project.serviceIfCreated<RuntimeIndex>()?.file(virtualFile.path) == null
        if (cachePresentation && pageKey != null) {
            pages?.get(pageKey)?.let { cached ->
                return Hover(null) { cached.takeIf { current(forReuse = true) && pages[pageKey] === cached } }
            }
        }

        val sizeExpression = runReadActionBlocking { if (file.isValid) VerifiedConstant.sizeExpressionAt(file, tokenOffset) else null }
        val hoverOffset = sizeExpression?.bindingOffset ?: tokenOffset
        val requests = project.service<NativeNavigationRequests>()
        val local = runReadActionBlocking {
            if (file.isValid && sizeExpression == null) SourceDocumentation.forDeclaration(file, hoverOffset) else null
        }
        fun request() = await(requests.hover(virtualFile, document, hoverOffset, includePaths = site.includes?.snapshotPaths))
        val markup = if (pageKey != null && pages != null) {
            pages.markup(pageKey, { current(forReuse = true) }, ::request)
        } else {
            request()
        }
        if (!current()) return null

        val text = markup.documentationText()
        val markdown = markup?.kind == MarkupKind.MARKDOWN
        val parts = HoverParts(text)
        val name = runReadActionBlocking {
            if (file.isValid) file.findElementAt(hoverOffset)?.takeIf(::isSlangIdentifier)?.text else null
        }
        val builtin = local == null && sizeExpression == null && markdown && parts.signature.isNotEmpty() &&
            parts.sourceLocation?.let {
                BuiltinFiles.moduleName(it) != null || BuiltinHoverDocumentation.builtinModuleAtLocation(it) != null
            } == true
        val externalUrl = name?.takeIf { builtin }?.let { ReferencePages.forBuiltin(it, parts.signature) }
        val preview = if (builtin && name !in derivativeOperators) {
            runReadActionBlocking { Page(HoverDefinition(parts.signature).render(project, document).toString(), externalUrl) }
        } else null

        return Hover(preview) {
            fun render() = render(
                file, site, sizeExpression, local, parts, markdown, name, externalUrl,
            )
            if (!current()) return@Hover null

            val page = if (cachePresentation && pageKey != null && pages != null && markup != null) {
                pages.render(pageKey, { current(forReuse = true) }, ::render)
            } else {
                render()
            }
            page?.takeIf { current() && (it.bufferRevision == null || it.bufferRevision == project.bufferRevision()) }
        }
    }

    private fun render(
        file: PsiFile,
        site: HoverSite,
        sizeExpression: VerifiedConstant.SizeExpression?,
        local: SourceDocumentation.Comment?,
        parts: HoverParts,
        markdown: Boolean,
        name: String?,
        externalUrl: String?,
    ): Page? {
        val project = file.project
        val virtualFile = file.virtualFile ?: return null
        val requests = project.service<NativeNavigationRequests>()
        val (document, stamp, offset) = site
        val hoverOffset = sizeExpression?.bindingOffset ?: offset
        val snapshotPaths = site.includes?.snapshotPaths
        derivativeCallHover(file, site, hoverOffset, parts)?.let { return it.copy(reusable = false) }
        val description = if (local == null) parts.description(project.takeIf { markdown }) else ""
        val declarationSpelling = if (parts.isConstructor && name != "init") "__init" else name
        val memberName = name?.takeIf { parts.hasMemberName(it) }
        val globalSignature = parts.bindingSignature("global")
        val localSignature = parts.bindingSignature("local")
        val locations = if (declarationSpelling != null && (parts.signature.isNotEmpty() || local == null && description.isBlank())) {
            await(requests.definitions(virtualFile, document, hoverOffset, verify = false, includePaths = snapshotPaths))
        } else {
            emptyList()
        }
        var reusable = locations != null
        val definitions = locations.orEmpty().distinct().mapNotNull { NavigationTargets.toPsiElement(it, project) }
        if (document.modificationStamp != stamp || project.isDisposed) {
            return null
        }

        val declaration = runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp) {
                return@runReadActionBlocking null
            }
            file.findElementAt(hoverOffset)?.takeIf { it.textMatches("__init") }?.let { return@runReadActionBlocking it }
            val roots = runningSlangClient(project)?.descriptor?.roots.orEmpty()
            val target = definitions.singleOrNull() ?: definitions.singleOrNull { candidate ->
                if (!candidate.isValid) return@singleOrNull false
                val candidateFile = candidate.containingFile
                val line = candidateFile.virtualFile?.let { parts.definitionLine(it, roots) } ?: return@singleOrNull false
                val candidateDocument = PsiDocumentManager.getInstance(project).getDocument(candidateFile) ?: return@singleOrNull false
                candidate.textOffset in 0..candidateDocument.textLength &&
                    candidateDocument.getLineNumber(candidate.textOffset) == line
            }
            if (target != null && target.isValid) {
                val targetLeaf = target.containingFile.findElementAt(target.textOffset)
                targetLeaf?.takeIf { it.textMatches("__init") }
                    ?: declarationSpelling?.let { declarationName(target, it) }
                    ?: target
            } else {
                declarationSpelling?.let {
                    parts.definitionLine(virtualFile, roots)?.let { line ->
                        declarationOnLine(file, document, line, hoverOffset, it)
                    }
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
        val structTarget = aggregate?.takeIf { it.document.modificationStamp == it.stamp }?.let { value ->
            val reply = await(
                requests.definitions(value.file, value.document, value.typeOffset, verify = false, includePaths = snapshotPaths),
            )
            reusable = reusable && reply != null
            val type = reply?.distinct()?.singleOrNull()
            type?.let { NavigationTargets.toPsiElement(it, project) }
        }

        return runReadActionBlocking {
            if (document.modificationStamp != stamp || project.isDisposed || !file.isValid) {
                return@runReadActionBlocking null
            }
            val sourceTarget = declaration?.takeIf { it.isValid }
            val source = local ?: sourceTarget?.let {
                SourceDocumentation.forDeclaration(it.containingFile, it.textOffset)
            }
            val shaderInterface = sourceTarget?.takeIf { name != null && it.textMatches(name) }
                ?.let(::shaderInterfaceDeclaration)?.takeIf { it.enrichesUsage }
            val member = if (shaderInterface == null && memberName != null) {
                sourceTarget?.let {
                    SourceStructMember.at(it.containingFile, it.textOffset, parts.isFunction, parts.signature)
                } ?: SourceStructMember.at(file, offset, parts.isFunction, parts.signature)?.takeIf {
                    // slangd does not always return a definition on the declaration itself.
                    parts.hasMemberName(memberName, it.owner)
                }
            } else {
                null
            }
            val variable = globalSignature?.takeIf { shaderInterface == null }?.let { binding ->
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
            val constructor = sourceTarget?.let { SourceStructMember.constructor(it, parts.signature) }
            val presentation = shaderInterface?.definition ?: constructor ?: member?.presentation() ?: variable ?: localPresentation
                ?: if (parts.isFunction) {
                    sourceTarget?.let(SourceFunctionSignature::definition)
                        ?: local?.let { file.findElementAt(hoverOffset)?.let(SourceFunctionSignature::definition) }
                        ?: HoverDefinition(parts.signature, SlangBundle.message("documentation.function"))
                } else {
                    val sourceSignature = sourceTarget?.let {
                        SourceSymbolSignature.at(it.containingFile, it.textOffset, parts.signature)
                    } ?: file.findElementAt(hoverOffset)?.takeIf { it.textMatches("__init") }?.let {
                        SourceFunctionSignature.definition(it)
                    }
                    sourceSignature ?: HoverDefinition(parts.signature)
                }
            if (sizeExpression != null) {
                val size = presentation.constantValue?.takeIf { it.all(Char::isDigit) } ?: return@runReadActionBlocking null
                val definition = HoverDefinition(sizeExpression.text, constantSize = size)
                return@runReadActionBlocking Page(definition.render(project, document).toString())
            }

            val revision = if ("StructuredBuffer" in presentation.signature) project.bufferRevision() else null
            val prepared = presentation.takeIf { it.signature.isNotEmpty() }
                ?.prepare(project, document, sourceTarget ?: file.findElementAt(hoverOffset))
            buildString {
                if (prepared != null) append(prepared.render())
                if (source != null) {
                    append(source.render(project))
                    if (parts.overloadNote != null) {
                        append(DocumentationMarkup.CONTENT_ELEMENT.addText(parts.overloadNote))
                    }
                } else if (markdown) {
                    append(SourceDocumentation.render(project, SourceDocumentation.parseHover(description), escapeHtml = false))
                } else if (parts.markdown.isNotBlank()) {
                    append(DocumentationMarkup.CONTENT_ELEMENT.child(HtmlChunk.raw(renderPlainDocumentation(parts.markdown))))
                }
            }.takeIf { it.isNotBlank() }?.let {
                val layoutPath = sourceTarget?.containingFile?.virtualFile?.path
                // Compiler evidence can change independently of PSI, colors and the selected variant.
                Page(it, externalUrl, reusable, parts.fileName, layoutPath, revision)
            }
        }
    }

    private fun derivativeCallHover(file: PsiFile, site: HoverSite, offset: Int, hover: HoverParts): Page? {
        val (document, stamp) = site
        val (spelling, argumentOffset) = runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp ||
                !PsiDocumentManager.getInstance(file.project).isCommitted(document)
            ) {
                return@runReadActionBlocking null
            }

            val token = file.findElementAt(offset) ?: return@runReadActionBlocking null
            val spelling = token.text
            if (spelling !in derivativeOperators) return@runReadActionBlocking null
            val previous = token.adjacentCodeToken(forward = false)
            if (previous?.textMatches(".") == true || previous?.textMatches(":") == true &&
                previous.adjacentCodeToken(forward = false)?.textMatches(":") == true
            ) {
                return@runReadActionBlocking null
            }
            val opening = token.adjacentCodeToken()?.takeIf { it.textMatches("(") } ?: return@runReadActionBlocking null
            // In bwd_diff(function)(...), signature help describes the outer call.
            spelling to opening.matchingCodeDelimiter("(", ")", limit = 512)?.adjacentCodeToken()
                ?.takeIf { it.textMatches("(") }?.textRange?.endOffset
        } ?: return null

        val operator = spelling.removePrefix("__")
        val virtualFile = file.virtualFile ?: return null
        val project = file.project
        val call = argumentOffset?.let { argument ->
            val paths = site.includes?.snapshotPaths
            val help = if (paths == null) {
                project.service<NativeSignatureRequests>().inEditor(virtualFile, document, argument, DERIVATIVE_SIGNATURE_TIMEOUT_MS)
            } else {
                AnalysisDeadline.open(DERIVATIVE_SIGNATURE_TIMEOUT_MS.milliseconds).use {
                    await(project.service<NativeNavigationRequests>().snapshotSignatureHelp(virtualFile, document, argument, paths))
                }
            }
            help?.signatures?.singleOrNull()?.takeIf { signature -> signature.label.startsWith("func $operator(") }
        }
        val location = hover.sourceLocation
        val builtin = location != null &&
            (BuiltinFiles.moduleName(location) != null || BuiltinHoverDocumentation.builtinModuleAtLocation(location) != null)
        if (call == null && hover.isFunction && hover.signature.substringBefore('(').substringAfterLast(' ') == spelling &&
            !builtin && ")(" !in hover.signature
        ) {
            return null
        }
        return runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp) return@runReadActionBlocking null

            val parts = call?.let {
                val label = "func $spelling" + it.label.removePrefix("func $operator")
                HoverParts("```\n$label\n```\n\n${it.documentation.documentationText()}")
            } ?: hover
            val signature = parts.signature.takeUnless { it.isBlank() || it == "static func $operator() -> void" } ?: spelling
            val definition = HoverDefinition(signature, SlangBundle.message("documentation.operator"))
            val description = parts.description(enrichIn = null).ifBlank { hover.description(enrichIn = null) }
            val forward = operator == "fwd_diff"
            val content = if (description.isNotBlank()) {
                SourceDocumentation.render(project, SourceDocumentation.parseHover(description), escapeHtml = false)
            } else {
                val summary = if (forward) {
                    SlangBundle.message("documentation.autodiff.forward")
                } else {
                    SlangBundle.message("documentation.autodiff.backward")
                }
                DocumentationMarkup.CONTENT_ELEMENT.addText(summary)
            }
            val html = buildString {
                append(definition.render(project, document))
                append(content)
            }
            val mode = if (forward) "forward" else "backward"
            Page(html, "https://docs.shader-slang.org/en/latest/auto-diff-tutorial-1.html#$mode-mode-differentiation")
        }
    }

    private fun declarationName(target: PsiElement, name: String): PsiElement? {
        val file = target.containingFile
        val offset = target.textOffset
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        if (offset !in 0..document.textLength) {
            return null
        }

        // slangd can report the declaration prefix rather than the identifier, including across imports.
        return declarationOnLine(file, document, document.getLineNumber(offset), offset, name)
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
            if (token.textMatches(name) && (name == "__init" || isSlangIdentifier(token))) {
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
            AnalysisDeadline.awaitOwned(request)
        } catch (unavailable: CompletionException) {
            logger.debug("Native hover unavailable", unavailable)
            null
        }
    }

    private class HoverParts(val markdown: String) {
        private val fence = SIGNATURE.find(markdown)
        val signature = fence?.groupValues?.get(1).orEmpty()
        val isFunction = signature.lineSequence().firstOrNull()?.let(FUNCTION::containsMatchIn) == true
        val isConstructor = CONSTRUCTOR.containsMatchIn(signature)
        private val bodyStart = bodyStart()
        private val bodyEnd = bodyEnd()
        private val rest = markdown.substring(bodyStart, bodyEnd)
        private val location = definitionFooter(rest)
        val sourceLocation = location?.groupValues?.get(1)
        val fileName = sourceLocation?.substringAfterLast('/')?.substringAfterLast('\\')
        val overloadNote = location?.let { rest.substring(it.range.last + 1).trim().takeIf(String::isNotEmpty) }

        private fun bodyStart(): Int {
            var start = fence?.range?.let { it.last + 1 } ?: 0
            while (start < markdown.length && markdown[start].isWhitespace()) start++
            return start
        }

        private fun bodyEnd(): Int {
            var end = markdown.length
            while (end > bodyStart && markdown[end - 1].isWhitespace()) end--
            return end
        }

        fun description(enrichIn: Project?): String {
            val footer = location ?: return rest
            if (enrichIn != null) {
                recoverDescription(enrichIn, footer)?.let { return it }
            }
            return rest.removeRange(footer.range).trim()
        }

        private fun recoverDescription(project: Project, footer: MatchResult): String? {
            val start = bodyStart + footer.range.first
            // The body parser trims whitespace. Recovery still requires a footer on its own
            // line in the original Markdown, with the original footer's trailing whitespace rules.
            if (start > 0 && markdown[start - 1] !in "\n\r\u0085\u2028\u2029") return null
            for (offset in bodyEnd until markdown.length) {
                if (markdown[offset] !in " \t\r\n") return null
            }

            val recovered = BuiltinHoverDocumentation.recover(project, footer, markdown.substring(0, start))
                ?: return null
            return buildString {
                if (footer.range.first > 0) {
                    append(rest.substring(0, footer.range.first).trimEnd())
                    append("\n\n")
                }
                append(recovered)
                overloadNote?.let { append("\n\n").append(it) }
            }
        }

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

    private const val DERIVATIVE_SIGNATURE_TIMEOUT_MS = 300
    private val derivativeOperators = setOf("fwd_diff", "bwd_diff", "__fwd_diff", "__bwd_diff")
    private val SIGNATURE = Regex("""(?s)\A```[^\n]*\n(.*?)\n```""")
    private val FUNCTION = Regex("""\bfunc\s+""")
    // At a call site slangd can spell the constructor as QualifiedType.init(...).
    private val CONSTRUCTOR = Regex("""^(?:(?:public|private|protected|internal)\s+)*(?:__init|[^\n(]+\.init)\s*[<(]""")
}
