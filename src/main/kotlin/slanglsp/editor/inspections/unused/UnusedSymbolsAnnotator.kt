package slanglsp.editor.inspections.unused

import slanglsp.gpu.connections.query.ResourceLinks
import com.intellij.codeHighlighting.HighlightDisplayLevel
import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInsight.intention.EmptyIntentionAction
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService.Companion.isDumb
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import org.eclipse.lsp4j.SymbolKind
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.SharedAnalysis
import slanglsp.compiler.isStandaloneSlangSource
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.editor.inspections.DeclarationPrefixes
import slanglsp.editor.inspections.InspectionSuppressions
import slanglsp.editor.navigation.ProjectUsageCandidates
import slanglsp.editor.navigation.UsageCandidates
import slanglsp.editor.navigation.UsageSearch
import slanglsp.language.generics.GenericDocuments
import slanglsp.language.generics.GenericTokens
import slanglsp.settings.project.ProjectSettings

/** Network and index work runs outside the read action; stale results are never applied. */
class UnusedSymbolsAnnotator : ExternalAnnotator<UnusedSymbolsAnnotator.Input, UnusedSymbolsAnnotator.Result>() {
    internal class StaleInput : RuntimeException()

    class Source internal constructor(
        val file: PsiFile,
        val document: Document,
        usage: ProjectUsageCandidates.Revision = file.project.service<ProjectUsageCandidates>().revision(),
    ) {
        val stamp: Long = document.modificationStamp
        internal val revision = UnusedRevision(file, document, stamp, usage)

        internal fun isCurrent(): Boolean = runReadActionBlocking {
            document.modificationStamp == stamp && file.isValid &&
                file.project.service<ProjectUsageCandidates>().revision() == revision.usage &&
                revision.observed == observedUses(file)
        }

        internal fun declarationsCurrent(): Boolean =
            file.isValid && document.modificationStamp == stamp &&
                file.project.service<ProjectSlangChanges>().slangPsiRevision == revision.usage.sources.psi

        internal fun checkCurrent() {
            ProgressManager.checkCanceled()
            if (!isCurrent()) {
                throw StaleInput()
            }
        }
    }

    @JvmRecord
    data class Input(
        val source: Source,
        @JvmField val text: String,
        val batchOnly: Boolean = false,
    ) {
        constructor(
            file: PsiFile,
            document: Document,
            text: String,
            batchOnly: Boolean = false,
        ) : this(Source(file, document), text, batchOnly)

        val file: PsiFile get() = source.file
        val document: Document get() = source.document
        val stamp: Long get() = source.stamp

        internal fun checkCurrent() = source.checkCurrent()

        internal fun refreshForAnalysis(): Input? {
            if (batchOnly) return this

            return runReadActionBlocking {
                if (document.modificationStamp != stamp || !file.isValid || isDumb(file.project)) {
                    return@runReadActionBlocking null
                }

                val previous = source.revision.usage
                val current = file.project.service<ProjectUsageCandidates>().revision()
                if (previous == current) return@runReadActionBlocking this

                // Refresh queued work after VFS, roots, or PSI changes. Edits in other buffers and
                // changes to the server or its settings still need a new inspection pass.
                if (previous.sources.documents != current.sources.documents ||
                    previous.server != current.server || previous.settings != current.settings
                ) return@runReadActionBlocking null

                copy(source = Source(file, document, current))
            }
        }

        internal fun prefixes(): DeclarationPrefixes = DeclarationPrefixes.forSnapshot(document, stamp, text)
    }

    @JvmRecord
    data class Candidate(
        val name: String,
        val kind: String,
        @JvmField val range: TextRange,
        val parameterOwner: Int? = null,
    ) {
        internal val isPadding: Boolean get() = kind == "field" && isPaddingName(name)

        fun message(): String {
            return when (kind) {
                "function" -> SlangBundle.message("unused.symbol.function", name)
                "method" -> SlangBundle.message("unused.symbol.method", name)
                "struct" -> SlangBundle.message("unused.symbol.struct", name)
                "class" -> SlangBundle.message("unused.symbol.class", name)
                "enum" -> SlangBundle.message("unused.symbol.enum", name)
                "field" -> SlangBundle.message("unused.symbol.field", name)
                "constant" -> SlangBundle.message("unused.symbol.constant", name)
                "parameter" -> SlangBundle.message("unused.symbol.parameter", name)
                else -> SlangBundle.message("unused.symbol.variable", name)
            }
        }

        fun removalText(): String {
            return when (kind) {
                "function" -> SlangBundle.message("unused.remove.function")
                "method" -> SlangBundle.message("unused.remove.method")
                "struct" -> SlangBundle.message("unused.remove.struct")
                "class" -> SlangBundle.message("unused.remove.class")
                "enum" -> SlangBundle.message("unused.remove.enum")
                "field" -> SlangBundle.message("unused.remove.field")
                "constant" -> SlangBundle.message("unused.remove.constant")
                "parameter" -> SlangBundle.message("unused.remove.parameter")
                else -> SlangBundle.message("unused.remove.variable")
            }
        }
    }

    @JvmRecord
    data class Result(
        val source: Source,
        @JvmField val unused: List<Candidate>,
        @JvmField val failure: String?,
        internal val removalRanges: Map<Candidate, TextRange> = emptyMap(),
        internal val parameterRemovalOwners: Set<Int> = emptySet(),
        private val dependencyRevision: Long? = null,
    ) {
        constructor(input: Input, unused: List<Candidate>) : this(input.source, unused, null)

        internal fun dependenciesCurrent(): Boolean =
            dependencyRevision == null || dependencyRevision == VirtualFileManager.getInstance().modificationCount
    }

    override fun getPairedBatchInspectionShortName(): String {
        return UnusedSymbolsInspection.ID
    }

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? {
        return if (hasErrors) null else collectForEditor(file)
    }

    override fun collectInformation(file: PsiFile): Input? {
        return collectForEditor(file)?.copy(batchOnly = true)
    }

    fun collectForEditor(file: PsiFile): Input? {
        if (!editorAnalysisEnabled(file)) {
            return null
        }
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        return Input(file, document, document.text)
    }

    internal fun editorAnalysisEnabled(file: PsiFile): Boolean {
        val project = file.project
        val virtualFile = file.virtualFile ?: return false
        if (Analysis.disabled(file) || ProjectSettings.getInstance(project).getState().useSlangdUnusedDiagnosticsOnly ||
            isDumb(project) || !ProjectFileIndex.getInstance(project).isInContent(virtualFile)) {
            return false
        }
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return false
        return !InspectionSuppressions.forDocument(document).suppressesFile(UnusedSymbolsInspection.ID)
    }

    override fun doAnnotate(input: Input): Result? {
        AnalysisTiming.start(if (input.batchOnly) "batch unused symbols" else "editor unused symbols", input.file.name)
            .use { timing ->
                return analyzeSafely(onFailure = { failure ->
                    if (input.batchOnly) {
                        Result(input.source, emptyList(), SlangBundle.message("analysis.batch.failed", "Unused symbols", failure.message))
                    } else {
                        null
                    }
                }) { annotateQueuedInput(input, timing) }
            }
    }

    private fun annotateQueuedInput(input: Input, timing: AnalysisTiming?): Result? {
        val current = input.refreshForAnalysis() ?: return null
        return try {
            annotate(current, timing)
        } catch (_: StaleInput) {
            // Retry one time within the same deadline if startup changed the project during analysis.
            val refreshed = current.refreshForAnalysis() ?: return null
            annotate(refreshed, timing)
        }
    }

    private fun <T> analyzeSafely(onFailure: (RuntimeException) -> T? = { null }, analyze: () -> T?): T? {
        return try {
            AnalysisDeadline.open().use { analyze() }
        } catch (_: StaleInput) {
            // Dropping one obsolete result should not cancel other files in the inspection queue.
            null
        } catch (canceled: ProcessCanceledException) {
            throw canceled
        } catch (failure: RuntimeException) {
            // An unavailable server or failed request cannot prove that a declaration is unused.
            Logger.getInstance(javaClass).debug("Unused symbol analysis unavailable", failure)
            onFailure(failure)
        }
    }

    private fun annotate(input: Input, timing: AnalysisTiming?): Result? {
        val slot = Analysis.slot(input) ?: return null
        return slot.compute(
            input.source.revision, checkBeforeJoin = input::checkCurrent, checkAfterJoin = input::checkCurrent,
            accept = { it?.dependenciesCurrent() == true },
        ) {
            analyze(input, timing).also { result ->
                input.checkCurrent()
                if (result?.dependenciesCurrent() == false) throw StaleInput()
            }
        }
    }

    private fun analyze(input: Input, timing: AnalysisTiming?): Result? {
        val disk = VirtualFileManager.getInstance().modificationCount
        val macros = ProjectSettings.getInstance(input.file.project).sourceAnalysisSettings().predefinedMacros
        var diskDependent = macros.isNotEmpty() || !isStandaloneSlangSource(input.file.virtualFile, input.text)
        val tokens = tokensFor(input)
        val candidates = declarationCandidates(input, tokens) ?: return null
        val declarations = candidates.filter { it.kind != "parameter" }
        val names = declarations.mapTo(hashSetOf(), Candidate::name)
        val occurrences = if (names.isEmpty()) emptyMap() else UsageCandidates.index(input.text, names, tokens.value)
        val unusedOffsets = UsageSearch.unusedOffsets(
            input.file, input.document, declarations.map { it.range.startOffset },
            timing, input.batchOnly, occurrences,
            onVerification = { file, text ->
                if (!diskDependent && file != input.file.virtualFile) {
                    diskDependent = !isStandaloneSlangSource(file, text)
                }
            },
            check = input::checkCurrent,
        )
        val unused = candidates.filter {
            it.range.startOffset !in input.source.revision.observed &&
                (it.kind == "parameter" || it.range.startOffset in unusedOffsets)
        }

        val removalRanges = if (unusedOffsets.isEmpty()) {
            emptyMap()
        } else {
            val removal = UnusedRemoval.Ranges(input.text, tokens.value, reuse = unusedOffsets.size > 1)
            buildMap {
                for (candidate in unused) {
                    ProgressManager.checkCanceled()
                    if (candidate.kind != "parameter" && !candidate.isPadding) {
                        removal.range(candidate)?.let { put(candidate, it) }
                    }
                }
            }
        }
        val parameterRemovalOwners = UnusedParameterRemoval.eligibleOwners(input.text, unused, input::prefixes)
        return Result(input.source, unused, null, removalRanges, parameterRemovalOwners, disk.takeIf { diskDependent })
    }

    internal fun refreshFix(input: Input, expected: Candidate, offset: Int): UnusedSymbolFix? = analyzeSafely {
        val tokens = tokensFor(input)
        val candidate = declarationCandidates(input, tokens, offset)?.firstOrNull {
            it.range.startOffset == offset && it.name == expected.name && it.kind == expected.kind
        } ?: return@analyzeSafely null
        if (candidate.isPadding || offset in input.source.revision.observed) return@analyzeSafely null
        val eligible = runReadActionBlocking {
            input.checkCurrent()
            !InspectionSuppressions.forDocument(input.document).suppresses(input.document, offset, UnusedSymbolsInspection.ID)
        }
        if (!eligible) return@analyzeSafely null

        // The fix verifies its own usages before writing. There is no need to recheck unrelated declarations.
        if (candidate.kind == "parameter") {
            val owners = UnusedParameterRemoval.eligibleOwners(input.text, listOf(candidate), input::prefixes)
            UnusedParameterRemoval.quickFix(input.source, candidate, owners)
        } else {
            UnusedRemoval.range(input.text, tokens.value, candidate)?.let { UnusedRemoval.quickFix(input.source, candidate, it) }
        }
    }

    private fun tokensFor(input: Input): Lazy<GenericTokens> = lazy(LazyThreadSafetyMode.NONE) {
        service<GenericDocuments>().cachedTokens(input.document, input.stamp) ?: GenericTokens.lex(input.text)
    }

    private fun declarationCandidates(input: Input, tokens: Lazy<GenericTokens>, offset: Int? = null): List<Candidate>? {
        val symbols = DocumentSymbolRequests.await(input.file, input.document, input.stamp, input.batchOnly)
        if (symbols == null) {
            check(!input.batchOnly) { SlangBundle.message("analysis.server.unavailable") }
            return null
        }
        input.checkCurrent()
        return buildList {
            for (symbol in DeclarationFacts.get(input, symbols)) {
                Analysis.collect(input.text, tokens, symbol, this, externallyUsed = false, member = false, offset = offset)
            }
        }
    }

    override fun apply(file: PsiFile, result: Result?, holder: AnnotationHolder) {
        if (result == null ||
            Analysis.disabled(file) ||
            ProjectSettings.getInstance(file.project).getState().useSlangdUnusedDiagnosticsOnly) {
            return
        }

        val source = result.source
        if (!source.isCurrent() || !result.dependenciesCurrent()) {
            return
        }
        if (result.failure != null) {
            holder.newAnnotation(HighlightSeverity.WARNING, result.failure).fileLevel().create()
            return
        }

        val key = HighlightDisplayKey.find(UnusedSymbolsInspection.ID) ?: return
        val level = InspectionProfileManager.getInstance(file.project).currentProfile.getErrorLevel(key, file)
        val batch = holder.isBatchMode
        val suppressions = InspectionSuppressions.forDocument(source.document)
        val inspectionAction = EmptyIntentionAction(SlangBundle.message("inspection.unused.name"))
        for (candidate in result.unused) {
            if (suppressions.suppresses(source.document, candidate.range.startOffset, UnusedSymbolsInspection.ID)) continue
            if (candidate.isPadding) {
                if (!batch) {
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(candidate.range)
                        .textAttributes(CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES)
                        .create()
                }
                continue
            }
            // This warning owns the hover when both inspections report the same name.
            val annotation = if (!batch && level == HighlightDisplayLevel.DO_NOT_SHOW) {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
            } else {
                holder.newAnnotation(HighlightSeverity.WEAK_WARNING, candidate.message())
                    .highlightType(ProblemHighlightType.LIKE_UNUSED_SYMBOL)
            }.range(candidate.range)
            val fix = if (candidate.kind == "parameter") {
                UnusedParameterRemoval.quickFix(source, candidate, result.parameterRemovalOwners)
            } else {
                result.removalRanges[candidate]?.let { UnusedRemoval.quickFix(source, candidate, it) }
            }
            val action = fix ?: inspectionAction.takeUnless { batch }
            if (action != null) {
                annotation.newFix(action).range(candidate.range).key(key).registerFix()
            }
            annotation.create()
        }
    }

    private object Analysis {
        private val BATCH = Key.create<UnusedAnalysis>("slang.unused.batch")
        private val SLOT_LOCK = Any()

        fun slot(input: Input): UnusedAnalysis? {
            val file = input.file
            if (!input.batchOnly) {
                return file.virtualFile?.let { file.project.service<OpenUnusedAnalyses>().slot(it) }
            }
            return file.getUserData(BATCH) ?: synchronized(SLOT_LOCK) {
                file.getUserData(BATCH) ?: UnusedAnalysis(singleRevision = true).also {
                    file.putUserData(BATCH, it)
                }
            }
        }

        fun collect(
            text: String,
            tokens: Lazy<GenericTokens>,
            symbol: DeclarationFacts.Symbol,
            result: MutableList<Candidate>,
            externallyUsed: Boolean,
            member: Boolean,
            offset: Int?,
        ) {
            ProgressManager.checkCanceled()
            val external = externallyUsed || symbol.kind == SymbolKind.Interface || symbol.external
            val kind =
                when (symbol.kind) {
                    SymbolKind.Struct -> "struct"
                    SymbolKind.Class -> "class"
                    SymbolKind.Enum -> "enum"
                    SymbolKind.Function -> if (member) "method" else "function"
                    SymbolKind.Method -> "method"
                    SymbolKind.Constant -> "constant"
                    SymbolKind.Field -> "field"
                    SymbolKind.Variable -> if (member) "field" else "variable"
                    else -> null
                }

            if (!external && kind != null && (offset == null || offset == symbol.range.startOffset) &&
                (kind != "field" || !hasInterfaceSemantic(tokens.value, symbol.range))
            ) {
                result.add(Candidate(symbol.name, kind, symbol.range))
            }

            if (offset == null || offset in symbol.range.endOffset..symbol.bodyEnd) {
                symbol.function?.collectUnusedCandidates(
                    text, result, includeParameters = !external,
                    parameterOwner = symbol.range.startOffset.takeIf { kind == "function" },
                    shared = tokens,
                )
            }

            val type = symbol.kind == SymbolKind.Struct || symbol.kind == SymbolKind.Class
            for (child in symbol.children) {
                collect(text, tokens, child, result, external || symbol.implementsInterface, type, offset)
            }
        }

        // A pipeline can consume an output by semantic even if the shader only constructs
        // the containing record positionally. Inspect this declarator, not other fields of the same name.
        private fun hasInterfaceSemantic(tokens: GenericTokens, range: TextRange): Boolean {
            val name = tokens.tokenAt(range.startOffset)
            if (name < 0) return false
            var needsType = tokens.word(name - 1) in namedFieldKeywords
            var depth = 0
            var i = name + 1
            while (i < tokens.size) {
                when (tokens.word(i)) {
                    ";", "{", "}" -> return false
                    "[", "<", "(" -> depth++
                    "]", ">", ")" -> if (depth > 0) depth--
                    "=", "," -> if (depth == 0) return false
                    ":" -> if (depth == 0) {
                        // In `var value: float4 : SV_Target1` the first colon introduces the type.
                        if (tokens.word(i + 1) == ":") i++
                        else if (needsType) needsType = false
                        else return true
                    }
                }
                i++
            }
            return false
        }

        fun disabled(file: PsiFile): Boolean {
            val key = HighlightDisplayKey.find(UnusedSymbolsInspection.ID)
            return key != null &&
                !InspectionProfileManager.getInstance(file.project).currentProfile.isToolEnabled(key, file)
        }
    }
}

private val paddingName = Regex("_*pad(?:ding)?(?:_?[0-9]+)?_*", RegexOption.IGNORE_CASE)
private val namedFieldKeywords = setOf("var", "let", "property")

internal fun isPaddingName(name: String): Boolean = paddingName.matches(name)

internal fun observedUses(file: PsiFile): Set<Int> =
    file.project.service<ResourceLinks>().protectedOffsets(file.virtualFile?.path)

internal data class UnusedRevision(
    val file: PsiFile,
    val document: Document,
    val stamp: Long,
    val usage: ProjectUsageCandidates.Revision,
    val observed: Set<Int> = observedUses(file),
)

internal typealias UnusedAnalysis = SharedAnalysis<UnusedRevision, UnusedSymbolsAnnotator.Result?>

/** Owns live results only while their editors are open. Closing detaches any in-flight producer too. */
@Service(Service.Level.PROJECT)
internal class OpenUnusedAnalyses(private val project: Project) : Disposable {
    private val editors = FileEditorManager.getInstance(project)
    private val slots = mutableMapOf<VirtualFile, UnusedAnalysis>()
    private var disposed = false

    init {
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    synchronized(slots) {
                        if (!source.isFileOpen(file)) slots.remove(file)
                    }
                }
            },
        )
    }

    fun slot(file: VirtualFile): UnusedAnalysis? = synchronized(slots) {
        if (disposed || project.isDisposed || !file.isValid || !editors.isFileOpen(file)) return null
        slots.getOrPut(file) { UnusedAnalysis(keepCompleted = true, singleRevision = true) }
    }

    override fun dispose() {
        synchronized(slots) {
            disposed = true
            slots.clear()
        }
    }
}
