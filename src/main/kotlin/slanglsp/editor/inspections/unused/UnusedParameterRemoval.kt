package slanglsp.editor.inspections.unused

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.NlsContexts
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.util.containers.MultiMap
import java.util.regex.Pattern
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.analysis.ModuleSourceSnapshots
import slanglsp.editor.inspections.DeclarationPrefixes
import slanglsp.editor.navigation.DefinitionLocations
import slanglsp.editor.navigation.SymbolLocation
import slanglsp.editor.navigation.UsageSearch
import slanglsp.language.CodeToken
import slanglsp.language.DelimiterPairs
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangLexer
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens
import slanglsp.server.ServerSettings
import slanglsp.server.protocol.DocumentUris

private const val HEADER_TRIVIA = """(?:\s++|(?>/\*(?s:.*?)\*/)|//[^\r\n]*+)"""
private val functionHeader = Pattern.compile("""$HEADER_TRIVIA*+(?:internal$HEADER_TRIVIA++)?([A-Za-z_]\w*)$HEADER_TRIVIA*+""")

/** Change a module-local signature only when every occurrence can be accounted for. */
internal object UnusedParameterRemoval {
    private val module = Regex("""(?m)^\s*(module|implementing)\s+""")
    private val scalarTypes = setOf("bool", "int", "uint", "half", "float", "double", "int32_t", "uint32_t", "int64_t", "uint64_t")
    private val unsupportedScope = setOf("import", "__import", "include", "using", "__exported")
    private val declarationBoundaries = setOf(";", "{", "}")
    private val removableModifiers = setOf("in", "const")
    private val parameterModifiers = removableModifiers + setOf("out", "inout", "ref", "constref")
    // Braces, statement boundaries, and ambiguous angles are unsupported even inside nested arguments.
    private val argumentBoundaries = setOf("<", ">", ">>", ";", "{", "}")

    fun eligibleOwners(
        text: String,
        candidates: List<UnusedSymbolsAnnotator.Candidate>,
        prefixes: () -> DeclarationPrefixes = { DeclarationPrefixes(text) },
    ): Set<Int> {
        val owners = candidates.mapNotNullTo(mutableSetOf(), UnusedSymbolsAnnotator.Candidate::parameterOwner)
        if (owners.isEmpty() || !module.containsMatchIn(text)) {
            return emptySet()
        }
        val boundaries = prefixes()
        val header = functionHeader.matcher(text)
        owners.removeIf { owner ->
            ProgressManager.checkCanceled()
            !header.region(boundaries.start(owner), owner).matches() || !validReturnType(header.group(1))
        }
        return owners
    }

    fun quickFix(
        input: UnusedSymbolsAnnotator.Source,
        candidate: UnusedSymbolsAnnotator.Candidate,
        eligibleOwners: Set<Int>,
    ): IntentionAction? {
        val owner = candidate.parameterOwner?.takeIf { it in eligibleOwners } ?: return null
        return RemoveParameterFix(input, candidate, owner)
    }

    sealed interface Plan<out K> {
        data class Edits<K>(val ranges: Map<K, List<TextRange>>) : Plan<K>
        data class SideEffects<K>(val arguments: Map<K, List<TextRange>>, val edits: Edits<K>) : Plan<K>
        data object Unsupported : Plan<Nothing>
    }

    fun <K> plan(
        texts: Map<K, String>,
        declaration: K,
        owner: Int,
        parameter: TextRange,
        verify: (K, List<Int>) -> Boolean,
    ): Plan<K> {
        val text = texts[declaration] ?: return Plan.Unsupported
        val source = tokenize(text) ?: return Plan.Unsupported
        val tokens = source.tokens

        val nameIndex = tokens.binarySearchBy(owner, selector = CodeToken::start)
        val name = tokens.getOrNull(nameIndex) ?: return Plan.Unsupported
        var first = nameIndex
        while (first > 0 && tokens[first - 1].text !in declarationBoundaries) {
            first--
        }
        val declarationPrefix = tokens.subList(first, nameIndex).map { it.text }
        val returnType = declarationPrefix.firstOrNull { it != "internal" } ?: return Plan.Unsupported
        if (!validReturnType(returnType) ||
            (declarationPrefix != listOf(returnType) && declarationPrefix != listOf("internal", returnType))) {
            return Plan.Unsupported
        }
        val signature = source.arguments(nameIndex + 1) ?: return Plan.Unsupported
        val after = tokens.subList(signature.close + 1, minOf(signature.close + 5, tokens.size)).map { it.text }
        if (after.firstOrNull() != "{" &&
            !(after.size == 4 && after[0] == "-" && after[1] == ">" && after[2].isAsciiIdentifier() && after[3] == "{")) {
            return Plan.Unsupported
        }
        val namedSyntax = returnType == "func"
        // No generics, defaults, semantics, or variadics in supported signatures.
        val parameters = signature.items.map { item ->
            val words = item.map { tokens[it].text }
            if (namedSyntax && words.size >= 3 && words[1] == ":") {
                tokens[item.first].range() to words.drop(2)
            } else if (!namedSyntax && words.size >= 2) {
                tokens[item.last].range() to words.dropLast(1)
            } else {
                return Plan.Unsupported
            }
        }
        if (parameters.any { (nameRange, type) ->
                !nameRange.substring(text).isAsciiIdentifier() || !type.last().isAsciiIdentifier() ||
                    type.dropLast(1).any { it !in parameterModifiers }
            }) {
            return Plan.Unsupported
        }
        val index = parameters.indexOfFirst { it.first == parameter }
        if (index < 0 || parameters[index].second.dropLast(1).any { it !in removableModifiers }) {
            return Plan.Unsupported
        }
        val parameterEdit = signature.removal(tokens, index)
        if (intersectsComment(listOf(parameterEdit), source.comments)) {
            return Plan.Unsupported
        }
        val declarationSites = NameSiteCollector(name.text)
        for ((i, token) in tokens.withIndex()) {
            ProgressManager.checkCanceled()
            declarationSites.visit(i, token)
        }
        val ownerDepth = declarationSites.sites.first { it.index == nameIndex }.depth - name.braceChange
        if (ownerDepth != 0) {
            return Plan.Unsupported
        }

        val editsByFile = mutableMapOf<K, List<TextRange>>()
        val sideEffectsByFile = mutableMapOf<K, List<TextRange>>()
        val usagesByFile = mutableMapOf<K, List<Int>>()
        val scalarParameter = parameters[index].second.last() in scalarTypes
        for ((file, fileText) in texts) {
            ProgressManager.checkCanceled()
            val declaresParameter = file == declaration
            if (!declaresParameter && name.text !in fileText) {
                if (!hasSupportedScope(fileText)) {
                    return Plan.Unsupported
                }
                continue
            }

            val usageSource = if (declaresParameter) source else tokenize(fileText, name.text) ?: return Plan.Unsupported
            val sites = if (declaresParameter) declarationSites.sites else usageSource.nameSites
            if (sites.isEmpty()) {
                continue
            }
            val usageTokens = usageSource.tokens
            val usages = mutableListOf<Int>()
            val edits = mutableListOf<TextRange>()
            val sideEffects = mutableListOf<TextRange>()
            if (declaresParameter) {
                edits.add(parameterEdit)
            }
            for ((i, depth) in sites) {
                ProgressManager.checkCanceled()
                if (declaresParameter && i == nameIndex) {
                    continue
                }
                // Other declarations, qualified references, and function values are not direct calls.
                val previous = usageTokens.getOrNull(i - 1)?.text
                if (depth <= 0 || previous == "." || previous == ":") {
                    return Plan.Unsupported
                }
                val call = usageSource.arguments(i + 1) ?: return Plan.Unsupported
                if (call.items.size != signature.items.size || call.items.any {
                        usageTokens[it.first].text.isAsciiIdentifier() && usageTokens.getOrNull(it.first + 1)?.text == ":"
                    }) {
                    return Plan.Unsupported
                }
                usages.add(usageTokens[i].start)
                val argument = call.items[index]
                if (!scalarParameter || !isScalarLiteral(usageTokens, argument)) {
                    sideEffects.add(TextRange(usageTokens[argument.first].start, usageTokens[argument.last].end))
                }
                edits.add(call.removal(usageTokens, index))
            }

            val ascending = edits.sortedBy { it.startOffset }
            if ((1 until ascending.size).any { ascending[it - 1].endOffset > ascending[it].startOffset } ||
                intersectsComment(ascending, usageSource.comments)) {
                return Plan.Unsupported
            }
            if (usages.isNotEmpty()) {
                usagesByFile[file] = usages
            }
            if (ascending.isNotEmpty()) {
                editsByFile[file] = ascending.asReversed()
            }
            if (sideEffects.isNotEmpty()) {
                sideEffectsByFile[file] = sideEffects
            }
        }
        for ((file, usages) in usagesByFile) {
            if (!verify(file, usages)) {
                return Plan.Unsupported
            }
        }
        val edits = Plan.Edits(editsByFile)
        return if (sideEffectsByFile.isNotEmpty()) Plan.SideEffects(sideEffectsByFile, edits) else edits
    }

    private fun intersectsComment(edits: List<TextRange>, comments: List<TextRange>): Boolean {
        var editIndex = 0
        var commentIndex = 0
        while (editIndex < edits.size && commentIndex < comments.size) {
            ProgressManager.checkCanceled()
            val edit = edits[editIndex]
            val comment = comments[commentIndex]
            when {
                edit.intersectsStrict(comment) -> return true
                comment.endOffset <= edit.startOffset || comment.isEmpty -> commentIndex++
                else -> editIndex++
            }
        }
        return false
    }

    private fun validReturnType(text: String): Boolean = text == "func" || text == "void" || text in scalarTypes

    private fun isScalarLiteral(tokens: List<CodeToken>, argument: IntRange): Boolean {
        val literal = tokens[argument.last]
        val first = tokens[argument.first]
        return when {
            argument.first == argument.last -> literal.type === SlangLexer.NUMBER || literal.text == "true" || literal.text == "false"
            argument.last == argument.first + 1 -> (first.text == "+" || first.text == "-") && literal.type === SlangLexer.NUMBER
            else -> false
        }
    }

    private data class ListSyntax(val open: Int, val close: Int, val items: List<IntRange>) {
        fun removal(tokens: List<CodeToken>, index: Int): TextRange {
            val item = items[index]
            return when {
                items.size == 1 -> TextRange(tokens[open].end, tokens[close].start)
                index < items.lastIndex -> TextRange(tokens[item.first].start, tokens[items[index + 1].first].start)
                else -> TextRange(tokens[item.first - 1].start, tokens[item.last].end)
            }
        }
    }

    private data class NameSite(val index: Int, val depth: Int)

    private class NameSiteCollector(private val name: String) {
        val sites = mutableListOf<NameSite>()
        private var depth = 0

        fun visit(index: Int, token: CodeToken) {
            depth += token.braceChange
            if (token.text == name) {
                sites.add(NameSite(index, depth))
            }
        }
    }

    private class Source(
        val tokens: List<CodeToken>,
        val comments: List<TextRange>,
        val nameSites: List<NameSite>,
    ) {
        private val delimiters by lazy(LazyThreadSafetyMode.NONE) {
            DelimiterPairs(tokens.size, { tokens[it].type }) { tokens[it].text in argumentBoundaries }
        }

        fun arguments(open: Int): ListSyntax? {
            if (tokens.getOrNull(open)?.type !== SlangLexer.LPAREN) return null
            val close = delimiters.closing(open) ?: return null
            val items = mutableListOf<IntRange>()
            var start = open + 1
            var index = start
            // Only inspect this list's separators. A nested call can read its own list without
            // making us scan the same arguments again for each enclosing call.
            while (index < close) {
                ProgressManager.checkCanceled()
                if (tokens[index].type === SlangLexer.COMMA) {
                    if (index == start) return null
                    items.add(start until index)
                    start = index + 1
                }
                index = (delimiters.closing(index) ?: index) + 1
            }
            if (start < close) items.add(start until close)
            else if (items.isNotEmpty()) return null
            return ListSyntax(open, close, items)
        }
    }

    private fun hasSupportedScope(text: String): Boolean {
        if (ModuleDirectives.header(text) == null) {
            return false
        }
        // Even a file without a name site can introduce unsupported scope or preprocessing.
        val needsScan = '#' in text || unsupportedScope.any { it in text }
        return !needsScan || sourceTokens(text).none { it.hasUnsupportedScope() }
    }

    private fun CodeToken.hasUnsupportedScope(): Boolean = type === SlangLexer.DIRECTIVE || text in unsupportedScope

    private fun tokenize(text: String, name: String? = null): Source? {
        val tokens = mutableListOf<CodeToken>()
        val comments = mutableListOf<TextRange>()
        val nameSites = name?.let(::NameSiteCollector)
        for (token in sourceTokens(text, includeComments = true)) {
            if (token.hasUnsupportedScope()) {
                return null
            }
            if (token.isComment) {
                comments.add(token.range())
            } else {
                nameSites?.visit(tokens.size, token)
                tokens.add(token)
            }
        }
        if (ModuleDirectives.header(tokens.iterator()) == null) {
            return null
        }
        return Source(tokens, comments, nameSites?.sites.orEmpty())
    }
}

private fun CodeToken.range(): TextRange = TextRange(start, end)

private val CodeToken.braceChange: Int get() = when (type) {
    SlangLexer.LBRACE -> 1
    SlangLexer.RBRACE -> -1
    else -> 0
}

private class RemoveParameterFix(
    private val input: UnusedSymbolsAnnotator.Source,
    private val candidate: UnusedSymbolsAnnotator.Candidate,
    private val owner: Int,
) : IntentionAction {
    private data class Change(
        val sources: Map<VirtualFile, ModuleSourceSnapshots.Source>,
        val plan: UnusedParameterRemoval.Plan<VirtualFile>,
        val structureStamp: Long,
        val settingsStamp: Long,
    ) {
        fun isCurrent(project: Project): Boolean =
            VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount == structureStamp &&
                ServerSettings.analysisGeneration(project) == settingsStamp &&
                sources.values.all { it.isCurrent() }
    }

    override fun getText(): String = candidate.removalText()

    override fun getFamilyName(): String = SlangBundle.message("unused.remove")

    override fun startInWriteAction(): Boolean = false

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean =
        file === input.file && current() && !DumbService.isDumb(project)

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        if (!isAvailable(project, editor, file)) {
            return
        }
        project.service<EditorAnalysisTasks>().launch(
            text,
            onFailure = {
                if (current()) {
                    showConflict(project, SlangBundle.message("unused.parameter.unverified"))
                }
            },
            compute = {
                AnalysisDeadline.open().use {
                    val structureStamp = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
                    val settingsStamp = ServerSettings.analysisGeneration(project)
                    val (sources, target) = runReadActionBlocking {
                        check(current())
                        val origin = ModuleSourceSnapshots.Source(input.file, input.document)
                        ModuleSourceSnapshots.collect(origin).orEmpty() to
                            SymbolLocation.at(DocumentUris.fileUri(input.file.virtualFile), input.document, owner)
                    }
                    val definitions = DefinitionLocations(deduplicateWireLocations = true)
                    val plan = UnusedParameterRemoval.plan(
                        sources.mapValues { it.value.text }, input.file.virtualFile, owner, candidate.range,
                    ) { file, offsets ->
                        val source = sources.getValue(file)
                        UsageSearch.processDefinitions(
                            source.file, source.document, offsets, verify = true,
                            check = { check(current() && source.isCurrent()) }, definitions = definitions,
                        ) { _, locations ->
                            locations.map(SymbolLocation::from).distinct().singleOrNull() == target
                        }
                    }
                    Change(sources, plan, structureStamp, settingsStamp)
                }
            },
        ) { change ->
            val (sources, plan) = change
            if (!current() || !change.isCurrent(project)) {
                return@launch
            }
            when (plan) {
                UnusedParameterRemoval.Plan.Unsupported ->
                    showConflict(project, SlangBundle.message("unused.parameter.unverified"))
                is UnusedParameterRemoval.Plan.SideEffects -> showSideEffectConflicts(project, sources, plan.arguments) {
                    apply(project, change, plan.edits)
                }
                is UnusedParameterRemoval.Plan.Edits -> apply(project, change, plan)
            }
        }
    }

    private fun apply(project: Project, change: Change, edits: UnusedParameterRemoval.Plan.Edits<VirtualFile>) {
        fun canApply(): Boolean =
            current() && change.isCurrent(project) && edits.ranges.keys.all { change.sources.getValue(it).isWritable() }

        if (!canApply()) {
            showConflict(project, SlangBundle.message("unused.parameter.unverified"))
            return
        }
        WriteCommandAction.runWriteCommandAction(project, SlangBundle.message("unused.parameter.change.signature"), null, {
            if (canApply()) {
                if (edits.ranges.size > 1) {
                    CommandProcessor.getInstance().markCurrentCommandAsGlobal(project)
                }
                for ((file, ranges) in edits.ranges) {
                    val document = change.sources.getValue(file).document
                    for (range in ranges) {
                        document.deleteString(range.startOffset, range.endOffset)
                    }
                }
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
        })
    }

    private fun current(): Boolean =
        input.isCurrent() && input.file.isWritable && input.document.isWritable

    private fun showConflict(project: Project, @NlsContexts.DialogMessage message: String) {
        Messages.showWarningDialog(project, message, SlangBundle.message("unused.parameter.change.signature"))
    }

    private fun showSideEffectConflicts(
        project: Project,
        sources: Map<VirtualFile, ModuleSourceSnapshots.Source>,
        arguments: Map<VirtualFile, List<TextRange>>,
        confirm: () -> Unit,
    ) {
        val conflicts = MultiMap<PsiElement, String>()
        for ((file, ranges) in arguments) {
            val psiFile = sources.getValue(file).file
            for (range in ranges) {
                val element = psiFile.findElementAt(range.startOffset) ?: continue
                conflicts.putValue(element, SlangBundle.message("unused.parameter.side.effects"))
            }
        }
        ParameterConflictsDialog(project, conflicts, confirm).showAndGet()
    }
}
