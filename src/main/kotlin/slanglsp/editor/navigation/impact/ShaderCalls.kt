package slanglsp.editor.navigation.impact

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import slanglsp.analysis.AnalysisDeadline
import slanglsp.editor.navigation.DefinitionLocations
import slanglsp.editor.navigation.FunctionRedeclarations
import slanglsp.editor.navigation.SymbolLocation
import slanglsp.editor.navigation.UsageSearch
import slanglsp.editor.navigation.shaders.ShaderNavigationItem
import slanglsp.language.CallSite
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.SourceDeclarations
import slanglsp.language.dependencies.DependencyBranches
import slanglsp.language.dependencies.DependencyPaths
import slanglsp.language.isSlangIdentifierToken
import slanglsp.server.protocol.DocumentUris
import slanglsp.settings.project.ProjectSettings

// Bound automatic work on generated shaders and headers with a large fan-out. File impact remains available.
private const val MAX_FILES = 64
private const val MAX_CHARACTERS = 1_000_000
private const val MAX_REQUESTS = 256

internal enum class DirectAccess { READ, WRITE }

internal class ImpactSite(
    val project: Project,
    val file: VirtualFile,
    val offset: Int,
    val line: Int,
    val column: Int,
    val owner: String,
    val target: String,
    val access: DirectAccess?,
)

/** Share prefixes across all hints reached from an entry point. */
internal class ImpactPath(val previous: ImpactPath?, val site: ImpactSite) {
    fun sites(): List<ImpactSite> = generateSequence(this) { it.previous }.map { it.site }.toList().asReversed()
}

private class Declaration(
    val location: SymbolLocation,
    val name: CodeToken,
    val references: List<CodeToken>,
    val calls: Set<Int> = emptySet(),
    val entry: ShaderNavigationItem? = null,
    val isFunction: Boolean = false,
    val binding: Boolean = false,
) {
    val edges = mutableListOf<Pair<Declaration, ImpactSite>>()
    val paths = linkedMapOf<ShaderNavigationItem, ImpactPath>()
}

private class Source(
    val file: PsiFile,
    val document: Document,
    val declarations: List<Declaration>,
    val accesses: Map<Int, DirectAccess>,
) {
    val length = document.textLength
}

private val typeKeywords = setOf("struct", "class", "enum", "interface", "typealias", "cbuffer", "tbuffer")
private val bindingSuffixes = setOf(";", ":", "[", "=")

/** Label only a complete returned value or the direct destination of a plain assignment.
 * Argument passing, references, chained receivers and compound operators stay unclassified. */
internal fun directAccess(tokens: List<CodeToken>, index: Int, scanner: FunctionRedeclarations.Scanner): DirectAccess? {
    fun word(position: Int) = tokens.getOrNull(position)?.text
    val start = if (word(index - 1) == ".") {
        if (tokens.getOrNull(index - 2)?.type?.isSlangIdentifierToken() != true) return null
        index - 2
    } else index
    val before = word(start - 1)
    if (before != "return" && before != "{" && before != ";") return null
    var after = index + 1
    if (word(after) == "[") after = (scanner.closingToken(after) ?: return null) + 1
    return when {
        before == "return" && word(after) == ";" -> DirectAccess.READ
        before != "return" && word(after) == "=" && word(after + 1) != "=" -> DirectAccess.WRITE
        else -> null
    }
}

/** Only complete bodies own calls. Header types and binding types can also have verified references. */
private fun scan(
    file: PsiFile,
    document: Document,
    roots: Map<Int, ShaderNavigationItem>,
    branches: DependencyBranches,
): Source {
    val uri = DocumentUris.fileUri(file.virtualFile)
    val tokens = SourceDeclarations(document.immutableCharSequence).tokens()
        .filter { branches.active(file.virtualFile, it.start) }.toList()
    val scanner = FunctionRedeclarations.Scanner(tokens)
    val declarations = mutableListOf<Declaration>()
    val accesses = mutableMapOf<Int, DirectAccess>()
    val bindings = mutableMapOf<Int, Int>()
    fun references(start: Int, end: Int, except: Int): List<CodeToken> = buildList {
        for (position in start until end) {
            val token = tokens[position]
            if (position != except && token.type.isSlangIdentifierToken()) add(token)
        }
    }
    var end = -1
    for ((index, name) in tokens.withIndex()) {
        ProgressManager.checkCanceled()
        if (index <= end) continue
        if (name.type === SlangLexer.LPAREN || name.type === SlangLexer.LBRACKET) {
            end = scanner.closingToken(index) ?: index
            continue
        }
        if (!name.type.isSlangIdentifierToken()) continue
        val next = tokens.getOrNull(index + 1)?.text
        if (tokens.getOrNull(index - 1)?.text in typeKeywords) {
            declarations.add(Declaration(SymbolLocation.at(uri, document, name.start), name, emptyList()))
            continue
        }
        if (next in bindingSuffixes) bindings[name.start] = index
        if (next != "(" && next != "<") continue
        val site = scanner.at(name.start)?.takeIf { it.hasBody } ?: continue
        val range = site.declarationRange ?: continue
        end = tokens.binarySearchBy(range.endOffset - 1, selector = CodeToken::start)
        val open = (index + 1 until end).firstOrNull {
            tokens[it].type === SlangLexer.LBRACE && scanner.closingToken(it) == end
        } ?: continue
        val calls = hashSetOf<Int>()
        for (position in open + 1 until end) {
            val token = tokens[position]
            if (token.type.isSlangIdentifierToken()) {
                directAccess(tokens, position, scanner)?.let { accesses[token.start] = it }
            }
            if (token.type !== SlangLexer.LPAREN || scanner.closingToken(position) == null) continue
            val call = CallSite.at(file, token.end) ?: continue
            if (call.openingOffset == token.start) calls.add(call.calleeOffset)
        }
        val start = tokens.binarySearchBy(range.startOffset, selector = CodeToken::start)
        if (start < 0) continue
        declarations.add(Declaration(
            SymbolLocation.at(uri, document, name.start), name, references(start, end, index),
            calls, roots[name.start], isFunction = true,
        ))
    }
    for ((offset, start) in scanner.bindingDeclarationStarts(bindings.keys)) {
        val index = bindings.getValue(offset)
        val first = tokens.binarySearchBy(start, selector = CodeToken::start)
        if (first < 0) continue
        declarations.add(Declaration(
            SymbolLocation.at(uri, document, offset), tokens[index], references(first, index, index), binding = true,
        ))
    }
    return Source(file, document, declarations.sortedBy { it.name.start }, accesses)
}

internal suspend fun verifiedDeclarations(
    files: List<PsiFile>,
    items: List<ShaderNavigationItem>,
    current: () -> Boolean,
): List<ImpactHint> {
    if (files.size > MAX_FILES) return emptyList()
    val entries = items.groupBy { it.file }
    val project = files.first().project
    val branches = readAction {
        val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
        DependencyBranches(settings.predefinedMacros, DependencyPaths(project, settings))
    }
    var remaining = MAX_CHARACTERS
    val sources = mutableListOf<Source>()
    for (file in files) {
        val source = readAction {
            if (!current() || !file.isValid) return@readAction null
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return@readAction null
            if (document.textLength > remaining) return@readAction null
            scan(file, document, entries[file.virtualFile].orEmpty().associateBy { it.symbol.offset }, branches)
        } ?: return emptyList()
        if (sources.isEmpty() && source.declarations.all { it.entry != null }) return emptyList()
        remaining -= source.length
        sources.add(source)
    }

    val context = currentCoroutineContext()
    val declarations = sources.flatMap { it.declarations }
    val locations = declarations.associateBy { it.location }
    val values = declarations.filterNot { it.isFunction }.mapTo(hashSetOf()) { it.name.text }
    // Names only prune impossible paths. Never use them to establish an edge.
    val callersByName = mutableMapOf<String, MutableSet<Declaration>>()
    for (owner in declarations) {
        context.ensureActive()
        for ((name, offset) in owner.references) {
            if (offset in owner.calls || name in values) {
                callersByName.getOrPut(name) { mutableSetOf() }.add(owner)
            }
        }
    }
    val relevant = hashSetOf<String>()
    val names = ArrayDeque(sources.first().declarations.filter { it.entry == null }.map { it.name.text })
    while (names.isNotEmpty()) {
        val name = names.removeFirst()
        if (!relevant.add(name)) continue
        for (caller in callersByName[name].orEmpty()) names.add(caller.name.text)
    }
    // Intersect the reverse slice with names reachable from an entry before spending requests.
    val byName = declarations.groupBy { it.name.text }
    val reachable = hashSetOf<String>()
    for (root in declarations) {
        if (root.entry != null) names.add(root.name.text)
    }
    while (names.isNotEmpty()) {
        context.ensureActive()
        val name = names.removeFirst()
        if (name !in relevant || !reachable.add(name)) continue
        for (owner in byName[name].orEmpty()) {
            for ((target, offset) in owner.references) {
                if (offset in owner.calls || target in values) names.add(target)
            }
        }
    }
    val requests = mutableMapOf<Source, MutableMap<Int, Declaration>>()
    var count = 0
    for (source in sources) {
        for (owner in source.declarations) {
            context.ensureActive()
            if (owner.name.text !in reachable) continue
            for ((name, offset) in owner.references) {
                if (name !in relevant || offset !in owner.calls && name !in values) continue
                if (++count > MAX_REQUESTS) return emptyList()
                requests.getOrPut(source) { linkedMapOf() }[offset] = owner
            }
        }
    }

    val definitions = DefinitionLocations(deduplicateWireLocations = true)
    runInterruptible(Dispatchers.IO) {
        AnalysisDeadline.open(6.seconds).use {
            for ((source, callers) in requests) {
                // Use only the definition phase of Find Usages. Its full search can invoke a compiler.
                UsageSearch.processDefinitions(
                    source.file, source.document, callers.keys.toList(), verify = true, definitions = definitions,
                    check = {
                        context.ensureActive()
                        if (!current()) throw CancellationException()
                    },
                ) { offset, targets ->
                    val target = targets.singleOrNull()?.let(SymbolLocation::from)?.let(locations::get)
                    val owner = callers.getValue(offset)
                    if (target != null && (!target.isFunction || offset in owner.calls)) {
                        runReadActionBlocking {
                            if (!current()) throw CancellationException()
                            val line = source.document.getLineNumber(offset)
                            val column = offset - source.document.getLineStartOffset(line)
                            owner.edges.add(target to ImpactSite(
                                project, source.file.virtualFile, offset, line + 1, column + 1, owner.name.text, target.name.text,
                                if (target.binding) source.accesses[offset] else null,
                            ))
                        }
                    }
                    true
                }
            }
        }
    }

    for (root in declarations) {
        val item = root.entry ?: continue
        context.ensureActive()
        val visited = hashSetOf(root)
        val pending = ArrayDeque<Declaration>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val owner = pending.removeFirst()
            for ((target, site) in owner.edges) {
                if (!visited.add(target)) continue
                target.paths[item] = ImpactPath(owner.paths[item], site)
                pending.add(target)
            }
        }
    }
    return sources.first().declarations.mapNotNull { declaration ->
        // Usages already covers every entry with a direct reference. Keep the full list for mixed paths.
        if (declaration.entry != null || declaration.paths.values.none { it.previous != null }) return@mapNotNull null
        val name = declaration.name
        ImpactHint(
            TextRange(name.start, name.end), name.text, declaration.paths.keys.toList(),
            declaration.paths, isFunction = declaration.isFunction,
        )
    }
}
