package slanglsp.editor.inspections.naming

import com.intellij.application.options.CodeStyle
import com.intellij.codeHighlighting.HighlightDisplayLevel
import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInspection.BatchQuickFix
import com.intellij.codeInspection.CommonProblemDescriptor
import com.intellij.codeInspection.IntentionAndQuickFixAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService.Companion.isDumb
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import kotlin.math.min
import org.eclipse.lsp4j.SymbolKind
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.editor.inspections.BatchFixSummary
import slanglsp.editor.inspections.BatchInspectionResults
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.editor.inspections.DeclarationPrefixes
import slanglsp.editor.inspections.InspectionSuppressions
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.editor.rename.RenamePlan
import slanglsp.editor.rename.VerifiedRenameHandler
import slanglsp.language.DeclarationParameters
import slanglsp.server.BuiltinFiles.BuiltinFile
import slanglsp.settings.codestyle.NamingRule
import slanglsp.settings.codestyle.SlangCodeStyleSettings

// Timing and analysis scopes do their work on entry and close.
class NamingAnnotator : ExternalAnnotator<NamingAnnotator.Input, NamingAnnotator.Result>() {
    @JvmRecord
    data class Input(
        val source: UnusedSymbolsAnnotator.Input,
        val rules: List<NamingRule>,
        val abbreviations: String,
        val batchOnly: Boolean
    )

    @JvmRecord data class Candidate(val name: String, @JvmField val category: NamingRule.Category, val range: TextRange)

    @JvmRecord data class Violation(val candidate: Candidate, val ruleName: String, val suggestion: String)

    @JvmRecord
    data class Result(
        val input: Input,
        val violations: List<Violation>,
        val unusedOffsets: Set<Int>,
        @JvmField val failure: String?
    )

    override fun getPairedBatchInspectionShortName(): String {
        return InconsistentNamingInspection.ID
    }

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? {
        return if (hasErrors) null else collect(file, false)
    }

    override fun collectInformation(file: PsiFile): Input? {
        return collect(file, true)
    }

    private fun collect(file: PsiFile, batchOnly: Boolean): Input? {
        if (Analysis.disabled(file) ||
            file.virtualFile == null ||
            file.virtualFile is BuiltinFile ||
            isDumb(file.project)) {
            return null
        }
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        if (InspectionSuppressions.forDocument(document).suppressesFile(InconsistentNamingInspection.ID)) {
            return null
        }
        val settings = CodeStyle.getSettings(file).getCustomSettings(SlangCodeStyleSettings::class.java)
        return Input(
            UnusedSymbolsAnnotator.Input(file, document, document.text, batchOnly),
            settings.namingRules,
            settings.NAMING_ABBREVIATIONS,
            batchOnly)
    }

    override fun doAnnotate(input: Input): Result? {
        AnalysisTiming.start(if (input.batchOnly) "batch naming" else "editor naming", input.source.file.name).use {
            val source = input.source.refreshForAnalysis() ?: input.source
            return annotate(if (source === input.source) input else input.copy(source = source))
        }
    }

    private fun annotate(input: Input): Result? {
        val source = input.source
        try {
            AnalysisDeadline.open().use {
                val symbols = DocumentSymbolRequests.await(source.file, source.document, source.stamp, input.batchOnly)
                if (symbols == null) {
                    check(!input.batchOnly) { SlangBundle.message("analysis.server.unavailable") }
                    return null
                }
                val declarations = DeclarationFacts.get(source, symbols)
                val unusedAnnotator = if (input.batchOnly) {
                    null
                } else {
                    UnusedSymbolsAnnotator().takeIf { annotator ->
                        runReadActionBlocking { annotator.editorAnalysisEnabled(source.file) }
                    }
                }
                val collected: MutableMap<Int?, Candidate?> = LinkedHashMap()
                val prefixes = source.prefixes()
                for (symbol in declarations) {
                    Analysis.collect(
                        source.text, symbol, null, collected, onTheFly = !input.batchOnly,
                        shareUnusedInputs = unusedAnnotator != null, prefixes = prefixes,
                    )
                }
                val abbreviations = NamingRule.Abbreviations(input.abbreviations)
                val violations = collected.values.mapNotNull { candidate ->
                    candidate?.let { Analysis.violation(input.rules, abbreviations, it) }
                }
                val unusedOffsets = if (unusedAnnotator != null && violations.isNotEmpty()) {
                    unusedOffsets(unusedAnnotator, source, violations)
                } else {
                    emptySet()
                }
                return Result(input, violations, unusedOffsets, null)
            }
        } catch (_: UnusedSymbolsAnnotator.StaleInput) {
            return null
        } catch (canceled: ProcessCanceledException) {
            throw canceled
        } catch (failure: RuntimeException) {
            Logger.getInstance(javaClass).debug("Naming analysis unavailable", failure)
            return if (input.batchOnly)
                Result(
                    input,
                    emptyList(),
                    emptySet(),
                    SlangBundle.message("analysis.batch.failed", "Naming", failure.message))
            else null
        }
    }

    private fun unusedOffsets(
        annotator: UnusedSymbolsAnnotator,
        source: UnusedSymbolsAnnotator.Input,
        violations: List<Violation>,
    ): Set<Int> {
        val unused = annotator.doAnnotate(source)?.unused ?: return emptySet()
        val offsets = violations.mapTo(hashSetOf()) { it.candidate.range.startOffset }
        return unused.filterNot { it.isPadding }.mapNotNullTo(hashSetOf()) { it.range.startOffset.takeIf(offsets::contains) }
    }

    override fun apply(file: PsiFile, result: Result?, holder: AnnotationHolder) {
        if (result == null || Analysis.disabled(file) || !result.input.source.source.declarationsCurrent()) {
            return
        }
        val current = CodeStyle.getSettings(file).getCustomSettings(SlangCodeStyleSettings::class.java)
        if (current.namingRules != result.input.rules || current.NAMING_ABBREVIATIONS != result.input.abbreviations) {
            return
        }
        if (result.failure != null) {
            holder.newAnnotation(HighlightSeverity.WARNING, result.failure).fileLevel().create()
            return
        }
        val key = HighlightDisplayKey.find(InconsistentNamingInspection.ID) ?: return
        val profile = InspectionProfileManager.getInstance(file.project).currentProfile
        val level = profile.getErrorLevel(key, file)
        val document = result.input.source.document
        val suppressions = InspectionSuppressions.forDocument(document)
        val unusedKey = HighlightDisplayKey.find(UnusedSymbolsInspection.ID)
        val unusedOffsets = result.unusedOffsets.takeIf {
            it.isNotEmpty() && result.input.source.source.isCurrent() && unusedKey != null &&
                profile.isToolEnabled(unusedKey, file) && profile.getErrorLevel(unusedKey, file) != HighlightDisplayLevel.DO_NOT_SHOW
        }.orEmpty()
        for ((candidate, ruleName, suggestion) in result.violations) {
            val offset = candidate.range.startOffset
            if (suppressions.suppresses(document, offset, InconsistentNamingInspection.ID)) continue
            val element = file.findElementAt(offset)
            if (element == null || element.text != candidate.name) {
                continue
            }
            // Informational styling must not compete with the unused warning for hover selection.
            // Its fix remains available through Alt+Enter over the entire identifier.
            val annotation = when {
                !result.input.batchOnly && level == HighlightDisplayLevel.DO_NOT_SHOW ->
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                offset in unusedOffsets && !suppressions.suppresses(document, offset, UnusedSymbolsInspection.ID) ->
                    holder
                        .newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .textAttributes(CodeInsightColors.WARNINGS_ATTRIBUTES)
                else -> holder.newAnnotation(
                    level.severity, SlangBundle.message("naming.warning", candidate.name, ruleName, suggestion))
            }
            annotation
                .range(TextRange.from(offset, min(2, candidate.name.length)))
                .newFix(NamingRenameFix(element, suggestion))
                .range(candidate.range)
                .key(key)
                .registerFix()
                .create()
        }
    }

    internal object Analysis {
        fun disabled(file: PsiFile): Boolean {
            val key = HighlightDisplayKey.find(InconsistentNamingInspection.ID)
            return key == null ||
                !InspectionProfileManager.getInstance(file.project).currentProfile.isToolEnabled(key, file)
        }

        fun collect(
            text: String,
            symbol: DeclarationFacts.Symbol,
            parent: SymbolKind?,
            result: MutableMap<Int?, Candidate?>,
            onTheFly: Boolean,
            shareUnusedInputs: Boolean,
            prefixes: DeclarationPrefixes = DeclarationPrefixes(text),
        ) {
            ProgressManager.checkCanceled()
            val end = symbol.range.endOffset
            val category = category(symbol.kind, parent, symbol.staticConstant)
            val function = symbol.function
            val parameterSyntax = function?.parameterSyntax(text)
            if (onTheFly && parameterSyntax != null && parameterSyntax.close == null) {
                return // Recovered parameter and local symbols are provisional too.
            }
            if (!symbol.external && category != null && parent != SymbolKind.Interface && !symbol.name.startsWith("__") &&
                (!onTheFly || function != null || NamingDeclarationSyntax.isComplete(text, end, category))) {
                result.putIfAbsent(symbol.range.startOffset, Candidate(symbol.name, category, symbol.range))
            }
            val prepareUnusedInputs = shareUnusedInputs && !symbol.external && symbol.kind != SymbolKind.Interface
            if (function != null) {
                for ((name, _, range) in function.localDeclarations(text, prepareUnusedInputs)) {
                    val category = if (prefixes.at(range.startOffset, end).staticConstant) {
                        NamingRule.Category.CONSTANTS
                    } else {
                        NamingRule.Category.LOCALS
                    }
                    result[range.startOffset] = Candidate(name, category, range)
                }
            }
            if (parameterSyntax != null) {
                NamingParameters.collect(parameterSyntax.parameters, result)
            } else if (symbol.kind == SymbolKind.Struct ||
                symbol.kind == SymbolKind.Class ||
                symbol.kind == SymbolKind.Interface) {
                NamingParameters.collect(DeclarationParameters.syntax(text, end, symbol.bodyEnd).parameters, result)
            }
            // Members may fulfill interface requirements without an explicit override modifier.
            val childParent = if (symbol.implementsInterface) SymbolKind.Interface else symbol.kind
            val shareChildUnusedInputs = prepareUnusedInputs && !symbol.implementsInterface
            for (child in symbol.children) {
                collect(text, child, childParent, result, onTheFly, shareChildUnusedInputs, prefixes)
            }
        }

        private fun category(kind: SymbolKind, parent: SymbolKind?, staticConstant: Boolean): NamingRule.Category? {
            val category =
                when (kind) {
                    SymbolKind.Struct,
                    SymbolKind.Class -> NamingRule.Category.TYPES
                    SymbolKind.Interface -> NamingRule.Category.INTERFACES
                    SymbolKind.Enum -> NamingRule.Category.ENUMS
                    SymbolKind.EnumMember -> NamingRule.Category.ENUM_MEMBERS
                    SymbolKind.Namespace -> NamingRule.Category.NAMESPACES
                    SymbolKind.Function,
                    SymbolKind.Method ->
                        if (parent == SymbolKind.Struct || parent == SymbolKind.Class) NamingRule.Category.METHODS
                        else NamingRule.Category.FUNCTIONS

                    SymbolKind.Field,
                    SymbolKind.Property -> NamingRule.Category.FIELDS
                    SymbolKind.Constant,
                    SymbolKind.Variable ->
                        when (parent) {
                            SymbolKind.Function,
                            SymbolKind.Method -> NamingRule.Category.LOCALS
                            SymbolKind.Struct,
                            SymbolKind.Class -> NamingRule.Category.FIELDS
                            else -> NamingRule.Category.GLOBALS
                        }

                    else -> null
                }
            if (staticConstant &&
                (category == NamingRule.Category.GLOBALS ||
                    category == NamingRule.Category.FIELDS ||
                    category == NamingRule.Category.LOCALS)) {
                return NamingRule.Category.CONSTANTS
            }
            return category
        }

        fun violation(rules: List<NamingRule>, abbreviations: NamingRule.Abbreviations, candidate: Candidate): Violation? {
            ProgressManager.checkCanceled()
            val rule = rules.firstOrNull { it.matches(candidate.category) } ?: return null
            val suggestion = rule.suggest(candidate.name, abbreviations)
            if (suggestion == candidate.name || !RenamePlan.validName(suggestion)) return null
            return Violation(candidate, rule.name, suggestion)
        }
    }
}

/** Uses the same verified, undoable rename plan as Refactor | Rename. */
private class NamingRenameFix(element: PsiElement, private val newName: String) : IntentionAndQuickFixAction(), BatchQuickFix {
    private val pointer = SmartPointerManager.createPointer(element)
    private val oldName: String = element.text

    override fun getName(): String {
        return SlangBundle.message("naming.rename", newName)
    }

    override fun getFamilyName(): String {
        return SlangBundle.message("naming.rename.selected")
    }

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        val element = pointer.element
        return element != null && element.isWritable && oldName == element.text && !isDumb(project)
    }

    override fun startInWriteAction(): Boolean {
        return false
    }

    override fun applyFix(project: Project, file: PsiFile?, editor: Editor?) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val request = request()
        VerifiedRenameHandler.RenameUi.queueRename(project, request.replacement, previewRequested = false, request.resolve)
    }

    override fun applyFix(
        project: Project,
        descriptors: Array<out CommonProblemDescriptor>,
        psiElementsToIgnore: MutableList<PsiElement>,
        refreshViews: Runnable?,
    ) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val fixes = descriptors.mapNotNull { descriptor ->
            val fix = descriptor.fixes?.firstNotNullOfOrNull { it as? NamingRenameFix } ?: return@mapNotNull null
            fix to descriptor
        }
        val requests = fixes.groupBy({ it.first }, { it.second }).map { (fix, problems) ->
            fix.request { problems.forEach(BatchInspectionResults::resolve) }
        }
        BatchInspectionResults.suppressPrematureSuccess(project)
        VerifiedRenameHandler.RenameUi.queueBatch(project, requests, refreshViews.takeIf { fixes.size == descriptors.size })
    }

    private fun request(onApplied: Runnable? = null): VerifiedRenameHandler.RenameUi.Request {
        // A preceding rename can reparse the whole file and invalidate a leaf pointer. Track the
        // selected range across those writes, never search by spelling (parameter names repeat).
        val file = pointer.containingFile
        val range = pointer.range
        val marker = if (onApplied != null && file != null && range != null) {
            PsiDocumentManager.getInstance(file.project).getDocument(file)
                ?.createRangeMarker(range.startOffset, range.endOffset)
        } else null
        fun current(): PsiElement? {
            if (marker == null) return pointer.element
            if (!marker.isValid || file == null || !file.isValid) return null
            return file.findElementAt(marker.startOffset)?.takeIf {
                it.textRange.startOffset == marker.startOffset && it.textRange.endOffset == marker.endOffset
            }
        }
        return VerifiedRenameHandler.RenameUi.Request(
            newName, onApplied, BatchFixSummary.Symbol(oldName, pointer),
            alreadyApplied = { current()?.textMatches(newName) == true },
            marker = marker,
        ) { current()?.takeIf { it.textMatches(oldName) } }
    }
}
