package slanglsp.editor.inspections.unused

import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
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
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.editor.inspections.DeclarationPrefixes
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
    ) {
        val stamp: Long = document.modificationStamp
        internal val revision = UnusedRevision(
            file, document, stamp, file.project.service<ProjectUsageCandidates>().revision(),
        )

        internal fun isCurrent(): Boolean =
            file.isValid && document.modificationStamp == stamp &&
                file.project.service<ProjectUsageCandidates>().revision() == revision.usage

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

        internal fun prefixes(): DeclarationPrefixes = DeclarationPrefixes.forSnapshot(document, stamp, text)
    }

    @JvmRecord
    data class Candidate(
        val name: String,
        val kind: String,
        @JvmField val range: TextRange,
        val parameterOwner: Int? = null,
    ) {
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
    ) {
        constructor(input: Input, unused: List<Candidate>) : this(input.source, unused, null)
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
        return !Analysis.disabled(file) &&
            !ProjectSettings.getInstance(project).getState().useSlangdUnusedDiagnosticsOnly &&
            !isDumb(project) && ProjectFileIndex.getInstance(project).isInContent(virtualFile)
    }

    override fun doAnnotate(input: Input): Result? {
        AnalysisTiming.start(if (input.batchOnly) "batch unused symbols" else "editor unused symbols", input.file.name)
            .use { timing ->
                try {
                    return AnalysisDeadline.open().use { annotate(input, timing) }
                } catch (_: StaleInput) {
                    // Dropping one obsolete result should not cancel other files in the inspection queue.
                    return null
                } catch (canceled: ProcessCanceledException) {
                    throw canceled
                } catch (failure: RuntimeException) {
                    // An unavailable server or failed request cannot prove that a declaration is unused.
                    Logger.getInstance(javaClass).debug("Unused symbol analysis unavailable", failure)
                    return if (input.batchOnly) {
                        Result(input.source, emptyList(), SlangBundle.message("analysis.batch.failed", "Unused symbols", failure.message))
                    } else {
                        null
                    }
                }
            }
    }

    private fun annotate(input: Input, timing: AnalysisTiming?): Result? {
        val slot = Analysis.slot(input) ?: return null
        return slot.compute(input.source.revision, checkBeforeJoin = input::checkCurrent, checkAfterJoin = input::checkCurrent) {
            analyze(input, timing).also { input.checkCurrent() }
        }
    }

    private fun analyze(input: Input, timing: AnalysisTiming?): Result? {
        val symbols = DocumentSymbolRequests.await(input.file, input.document, input.stamp, input.batchOnly)
        if (symbols == null) {
            check(!input.batchOnly) { SlangBundle.message("analysis.server.unavailable") }
            return null
        }
        input.checkCurrent()
        val tokens = lazy(LazyThreadSafetyMode.NONE) {
            service<GenericDocuments>().cachedTokens(input.document, input.stamp) ?: GenericTokens.lex(input.text)
        }
        val candidates = buildList {
            for (symbol in DeclarationFacts.get(input, symbols)) {
                Analysis.collect(input.text, tokens, symbol, this, externallyUsed = false, member = false)
            }
        }

        val declarations = candidates.filter { it.kind != "parameter" }
        val names = declarations.mapTo(hashSetOf(), Candidate::name)
        val occurrences = if (names.isEmpty()) emptyMap() else UsageCandidates.index(input.text, names, tokens.value)
        val unusedOffsets = UsageSearch.unusedOffsets(
            input.file, input.document, declarations.map { it.range.startOffset },
            timing, input.batchOnly, occurrences, check = input::checkCurrent,
        )
        val unused = candidates.filter { it.kind == "parameter" || it.range.startOffset in unusedOffsets }

        val removalRanges = if (unusedOffsets.isEmpty()) {
            emptyMap()
        } else {
            val removal = UnusedRemoval.Ranges(input.text, tokens.value, reuse = unusedOffsets.size > 1)
            buildMap {
                for (candidate in unused) {
                    ProgressManager.checkCanceled()
                    if (candidate.kind != "parameter") {
                        removal.range(candidate)?.let { put(candidate, it) }
                    }
                }
            }
        }
        val parameterRemovalOwners = UnusedParameterRemoval.eligibleOwners(input.text, unused, input::prefixes)
        return Result(input.source, unused, null, removalRanges, parameterRemovalOwners)
    }

    override fun apply(file: PsiFile, result: Result?, holder: AnnotationHolder) {
        if (result == null ||
            Analysis.disabled(file) ||
            ProjectSettings.getInstance(file.project).getState().useSlangdUnusedDiagnosticsOnly) {
            return
        }

        val source = result.source
        if (!source.isCurrent()) {
            return
        }
        if (result.failure != null) {
            holder.newAnnotation(HighlightSeverity.WARNING, result.failure).fileLevel().create()
            return
        }

        for (candidate in result.unused) {
            // This warning owns the hover; naming only contributes informational styling and a menu action.
            var annotation =
                holder
                    .newAnnotation(HighlightSeverity.WEAK_WARNING, candidate.message())
                    .range(candidate.range)
                    .highlightType(ProblemHighlightType.LIKE_UNUSED_SYMBOL)
            val fix = if (candidate.kind == "parameter") {
                UnusedParameterRemoval.quickFix(source, candidate, result.parameterRemovalOwners)
            } else {
                result.removalRanges[candidate]?.let { UnusedRemoval.quickFix(source, candidate, it) }
            }
            if (fix != null) {
                annotation = annotation.newFix(fix).range(candidate.range).registerFix()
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
            member: Boolean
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

            if (!external && kind != null) {
                result.add(Candidate(symbol.name, kind, symbol.range))
            }

            symbol.function?.collectUnusedCandidates(
                text, result, includeParameters = !external,
                parameterOwner = symbol.range.startOffset.takeIf { kind == "function" },
                shared = tokens,
            )

            val type = symbol.kind == SymbolKind.Struct || symbol.kind == SymbolKind.Class
            for (child in symbol.children) {
                collect(text, tokens, child, result, external || symbol.implementsInterface, type)
            }
        }

        fun disabled(file: PsiFile): Boolean {
            val key = HighlightDisplayKey.find(UnusedSymbolsInspection.ID)
            return key != null &&
                !InspectionProfileManager.getInstance(file.project).currentProfile.isToolEnabled(key, file)
        }
    }
}

internal data class UnusedRevision(
    val file: PsiFile,
    val document: Document,
    val stamp: Long,
    val usage: ProjectUsageCandidates.Revision,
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
