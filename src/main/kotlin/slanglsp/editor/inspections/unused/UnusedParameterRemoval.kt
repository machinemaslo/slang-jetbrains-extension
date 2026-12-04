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
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.containers.MultiMap
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.editor.navigation.SymbolLocation
import slanglsp.editor.navigation.UsageSearch
import slanglsp.language.SlangLexer
import slanglsp.server.ServerSettings
import slanglsp.server.protocol.DocumentUris

/** Change a module-local signature only when every occurrence can be accounted for. */
internal object UnusedParameterRemoval {
    private val module = Regex("""(?m)^\s*(module|implementing)\s+""")
    private val prefix = Regex("""\s*(internal\s+)?([A-Za-z_]\w*)\s*""")
    private val identifier = Regex("""[A-Za-z_]\w*""")
    private val scalarTypes = setOf("bool", "int", "uint", "half", "float", "double", "int32_t", "uint32_t", "int64_t", "uint64_t")
    private val unsupportedScope = setOf("import", "__import", "include", "using", "__exported")
    private val declarationBoundaries = setOf(";", "{", "}")
    private val removableModifiers = setOf("in", "const")
    private val parameterModifiers = removableModifiers + setOf("out", "inout", "ref", "constref")

    fun quickFix(input: UnusedSymbolsAnnotator.Input, candidate: UnusedSymbolsAnnotator.Candidate): IntentionAction? {
        val owner = candidate.parameterOwner ?: return null
        if (header(input.text, owner) == null || !module.containsMatchIn(input.text)) {
            return null
        }
        return RemoveParameterFix(input, candidate, owner)
    }

    sealed interface Plan<out K> {
        data class Edits<K>(val ranges: Map<K, List<TextRange>>) : Plan<K>
        data class SideEffects<K>(val arguments: Map<K, List<TextRange>>, val edits: Edits<K>) : Plan<K>
        data object Unsupported : Plan<Nothing>
    }

    data class ModuleHeader(val primary: Boolean, val path: ModulePath)

    data class ModulePath(val paths: List<String>) {
        val identity: String get() = paths.last().removeSuffix(".slang")

        fun fileNames(): List<String> = paths.flatMap { path ->
            val name = if (path.endsWith(".slang")) path else "$path.slang"
            listOf(name, "$name.md")
        }
    }

    fun moduleHeader(text: String): ModuleHeader? = moduleHeader(tokenize(text, headerOnly = true).tokens)

    private fun moduleHeader(tokens: List<Token>): ModuleHeader? {
        val command = tokens.firstOrNull()?.text
        if (command != "module" && command != "implementing") {
            return null
        }
        return modulePath(tokens, 0)?.let { ModuleHeader(command == "module", it) }
    }

    fun includes(text: String): List<ModulePath>? {
        val tokens = tokenize(text).tokens
        return tokens.mapIndexedNotNull { index, token ->
            if (token.text == "__include") {
                if (token.depth != 0) return null
                modulePath(tokens, index) ?: return null
            } else {
                null
            }
        }
    }

    private fun modulePath(tokens: List<Token>, start: Int): ModulePath? {
        val first = tokens.getOrNull(start + 1) ?: return null
        if (first.type === SlangLexer.STRING) {
            val path = first.text.removeSurrounding("\"")
            return if (path != first.text && path.matches(Regex("""[A-Za-z0-9_./-]+""")) &&
                tokens.getOrNull(start + 2)?.text == ";") {
                ModulePath(listOf(path))
            } else {
                null
            }
        }
        val parts = mutableListOf<String>()
        var i = start + 1
        while (i < tokens.size) {
            val names = tokens[i].text.split('.')
            if (names.any { !isIdentifier(it) }) return null
            parts.addAll(names)
            when (tokens.getOrNull(i + 1)?.text) {
                ";" -> return ModulePath(listOf(parts.joinToString("/"), parts.joinToString("/").replace('_', '-')).distinct())
                "." -> i += 2
                else -> return null
            }
        }
        return null
    }

    fun <K> plan(
        texts: Map<K, String>,
        declaration: K,
        owner: Int,
        parameter: TextRange,
        verify: (K, List<Int>) -> Boolean,
    ): Plan<K> {
        val text = texts[declaration] ?: return Plan.Unsupported
        val sources = texts.mapValues { (_, text) -> tokenize(text) }
        val source = sources.getValue(declaration)
        val tokens = source.tokens
        if (sources.values.any { file ->
                moduleHeader(file.tokens) == null ||
                    file.tokens.any { it.type === SlangLexer.DIRECTIVE || it.text in unsupportedScope }
            }) {
            return Plan.Unsupported
        }

        val nameIndex = tokens.indexOfFirst { it.range.startOffset == owner }
        val name = tokens.getOrNull(nameIndex) ?: return Plan.Unsupported
        if (name.depth != 0) {
            return Plan.Unsupported
        }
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
        val signature = parseList(tokens, nameIndex + 1) ?: return Plan.Unsupported
        val after = tokens.subList(signature.close + 1, minOf(signature.close + 5, tokens.size)).map { it.text }
        if (after.firstOrNull() != "{" &&
            !(after.size == 4 && after[0] == "-" && after[1] == ">" && isIdentifier(after[2]) && after[3] == "{")) {
            return Plan.Unsupported
        }
        val namedSyntax = returnType == "func"
        // No generics, defaults, semantics, or variadics in supported signatures.
        val parameters = signature.items.map { item ->
            val words = item.map { tokens[it].text }
            if (namedSyntax && words.size >= 3 && words[1] == ":") {
                tokens[item.first].range to words.drop(2)
            } else if (!namedSyntax && words.size >= 2) {
                tokens[item.last].range to words.dropLast(1)
            } else {
                return Plan.Unsupported
            }
        }
        if (parameters.any { (nameRange, type) ->
                !isIdentifier(nameRange.substring(text)) || !isIdentifier(type.last()) ||
                    type.dropLast(1).any { it !in parameterModifiers }
            }) {
            return Plan.Unsupported
        }
        val index = parameters.indexOfFirst { it.first == parameter }
        if (index < 0 || parameters[index].second.dropLast(1).any { it !in removableModifiers }) {
            return Plan.Unsupported
        }

        val editsByFile = mutableMapOf<K, List<TextRange>>()
        val sideEffectsByFile = mutableMapOf<K, List<TextRange>>()
        for ((file, usageSource) in sources) {
            val usageTokens = usageSource.tokens
            val usages = mutableListOf<Int>()
            val edits = mutableListOf<TextRange>()
            val sideEffects = mutableListOf<TextRange>()
            if (file == declaration) {
                edits.add(signature.removal(tokens, index))
            }
            for ((i, token) in usageTokens.withIndex()) {
                if ((file == declaration && i == nameIndex) || token.text != name.text) {
                    continue
                }
                // Other declarations, qualified references, and function values are not direct calls.
                if (token.depth <= name.depth || usageTokens.getOrNull(i - 1)?.text in setOf(".", ":")) {
                    return Plan.Unsupported
                }
                val call = parseList(usageTokens, i + 1) ?: return Plan.Unsupported
                if (call.items.size != signature.items.size || call.items.any {
                        isIdentifier(usageTokens[it.first].text) && usageTokens.getOrNull(it.first + 1)?.text == ":"
                    }) {
                    return Plan.Unsupported
                }
                usages.add(token.range.startOffset)
                val argument = call.items[index].map(usageTokens::get)
                if (parameters[index].second.last() !in scalarTypes || !isScalarLiteral(argument)) {
                    sideEffects.add(argument.first().range.union(argument.last().range))
                }
                edits.add(call.removal(usageTokens, index))
            }

            if (!verify(file, usages)) {
                return Plan.Unsupported
            }
            if (sideEffects.isNotEmpty()) {
                sideEffectsByFile[file] = sideEffects
            }
            val ascending = edits.sortedBy { it.startOffset }
            if (ascending.zipWithNext().any { (a, b) -> a.endOffset > b.startOffset } ||
                usageSource.comments.any { comment -> ascending.any { it.intersectsStrict(comment) } }) {
                return Plan.Unsupported
            }
            if (ascending.isNotEmpty()) {
                editsByFile[file] = ascending.asReversed()
            }
        }
        val edits = Plan.Edits(editsByFile)
        return if (sideEffectsByFile.isNotEmpty()) Plan.SideEffects(sideEffectsByFile, edits) else edits
    }

    private fun header(text: String, owner: Int): MatchResult? {
        val start = maxOf(text.lastIndexOf(';', owner), text.lastIndexOf('}', owner), text.lastIndexOf('{', owner)) + 1
        val header = text.substring(start, owner)
            .replace(Regex("""(?s)/\*.*?\*/|//[^\r\n]*"""), " ")
        return prefix.matchEntire(header)?.takeIf { validReturnType(it.groupValues[2]) }
    }

    private fun validReturnType(text: String): Boolean = text == "func" || text == "void" || text in scalarTypes

    private fun isIdentifier(text: String): Boolean = identifier.matches(text)

    private fun isScalarLiteral(argument: List<Token>): Boolean {
        val literal = argument.last()
        return when {
            argument.size == 1 && literal.text in setOf("true", "false") -> true
            argument.size == 1 -> literal.type === SlangLexer.NUMBER
            argument.size == 2 -> argument.first().text in setOf("+", "-") && literal.type === SlangLexer.NUMBER
            else -> false
        }
    }

    private data class ListSyntax(val open: Int, val close: Int, val items: List<IntRange>) {
        fun removal(tokens: List<Token>, index: Int): TextRange {
            val item = items[index]
            return when {
                items.size == 1 -> TextRange(tokens[open].range.endOffset, tokens[close].range.startOffset)
                index < items.lastIndex -> TextRange(tokens[item.first].range.startOffset, tokens[items[index + 1].first].range.startOffset)
                else -> TextRange(tokens[item.first - 1].range.startOffset, tokens[item.last].range.endOffset)
            }
        }
    }

    private fun parseList(tokens: List<Token>, open: Int): ListSyntax? {
        if (tokens.getOrNull(open)?.text != "(") {
            return null
        }
        val items = mutableListOf<IntRange>()
        val closers = ArrayDeque<String>()
        var start = open + 1
        for (i in start until tokens.size) {
            val text = tokens[i].text
            if (closers.isEmpty()) {
                if (text == ")") {
                    if (i > start) {
                        items.add(start until i)
                    } else if (items.isNotEmpty()) {
                        return null
                    }
                    return ListSyntax(open, i, items)
                }
                if (text == ",") {
                    if (i == start) {
                        return null
                    }
                    items.add(start until i)
                    start = i + 1
                    continue
                }
            }
            when (text) {
                "(" -> closers.addLast(")")
                "[" -> closers.addLast("]")
                ")", "]" -> if (closers.removeLastOrNull() != text) return null
                // Angle brackets might hide argument separators. Do not guess at their meaning.
                "<", ">", ">>", ";", "{", "}" -> return null
            }
        }
        return null
    }

    private data class Token(val text: String, val range: TextRange, val type: IElementType, val depth: Int)
    private data class Source(val tokens: List<Token>, val comments: List<TextRange>)

    private fun tokenize(text: String, headerOnly: Boolean = false): Source {
        val lexer = SlangLexer()
        lexer.start(text)
        val tokens = mutableListOf<Token>()
        val comments = mutableListOf<TextRange>()
        var depth = 0
        while (true) {
            ProgressManager.checkCanceled()
            val type = lexer.tokenType ?: break
            val range = TextRange(lexer.tokenStart, lexer.tokenEnd)
            when (type) {
                TokenType.WHITE_SPACE -> Unit
                SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT -> comments.add(range)
                else -> {
                    val word = range.substring(text)
                    if (word == "}") {
                        depth--
                    }
                    tokens.add(Token(word, range, type, depth))
                    if (word == "{") {
                        depth++
                    }
                    if (headerOnly && (word == ";" || word == "{")) {
                        break
                    }
                }
            }
            lexer.advance()
        }
        return Source(tokens, comments)
    }
}

private class RemoveParameterFix(
    private val input: UnusedSymbolsAnnotator.Input,
    private val candidate: UnusedSymbolsAnnotator.Candidate,
    private val owner: Int,
) : IntentionAction {
    private data class Change(
        val sources: Map<VirtualFile, ParameterModuleSources.Source>,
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
                        val origin = ParameterModuleSources.Source(input.file, input.document)
                        ParameterModuleSources.collect(origin).orEmpty() to
                            SymbolLocation.at(DocumentUris.fileUri(input.file.virtualFile), input.document, owner)
                    }
                    val plan = UnusedParameterRemoval.plan(
                        sources.mapValues { it.value.text }, input.file.virtualFile, owner, candidate.range,
                    ) { file, offsets ->
                        val source = sources.getValue(file)
                        UsageSearch.processDefinitions(source.file, source.document, offsets, verify = true, check = {
                            check(current() && source.isCurrent())
                        }) { _, locations ->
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
        input.file.isValid && input.file.isWritable && input.document.isWritable &&
            input.document.modificationStamp == input.stamp &&
            PsiModificationTracker.getInstance(input.file.project).modificationCount == input.projectStamp

    private fun showConflict(project: Project, @NlsContexts.DialogMessage message: String) {
        Messages.showWarningDialog(project, message, SlangBundle.message("unused.parameter.change.signature"))
    }

    private fun showSideEffectConflicts(
        project: Project,
        sources: Map<VirtualFile, ParameterModuleSources.Source>,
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
