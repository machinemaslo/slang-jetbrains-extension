package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.sourceNameEnd
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.LiveSourceRevisions
import slanglsp.settings.project.ProjectSettings
import slanglsp.server.nativeclient.NativeVerification
import slanglsp.server.nativeclient.forEachVerificationReply
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.server.nativeclient.serverStatusChanged
import slanglsp.server.protocol.DocumentUris
import slanglsp.server.protocol.mapDefinitionLocations

/** Uses the compiler's active scopes, include resolution and displayed types to verify gutter targets. */
@Service(Service.Level.PROJECT)
internal class ForwardDeclarationAnalysis(private val project: Project, private val scope: CoroutineScope) : Disposable {
    data class Location(val source: SourceVersion, val offset: Int)

    data class Match(val toBody: Boolean, val locations: List<Location>)

    data class SourceVersion(val file: VirtualFile, val stamp: Long, val savedStamp: Long?) {
        fun matches(document: Document): Boolean = file.isValid &&
            (document.modificationStamp == stamp ||
                savedStamp == file.modificationStamp && !FileDocumentManager.getInstance().isDocumentUnsaved(document))
    }

    private data class Revision(
        val slangPsi: Long,
        val indexing: Long,
        val sources: LiveSourceRevisions.SourceRevision,
        val externalEdits: Long,
    )

    private class Entry(val revision: Revision, val stamp: Long) {
        @Volatile
        var matches: Map<Int, Match> = emptyMap()
        var task: Job? = null
    }

    private val lock = Any()
    private val slangPsi = PsiModificationTracker.getInstance(project).forLanguage(SlangLanguage.INSTANCE)
    private val indexing = DumbService.getInstance(project).modificationTracker
    private val sourceRevisions = project.service<LiveSourceRevisions>()
    private val projectFiles = ProjectFileIndex.getInstance(project)
    private val externalEdits = AtomicLong()
    private var resolver: Resolver? = null

    init {
        service<LocalSourceChanges>().onChange(this) { file ->
            synchronized(lock) {
                if (file != null && resolver?.externalSources?.contains(file) == true) {
                    externalEdits.incrementAndGet()
                    resolver = null
                }
            }
        }
        val connection = project.messageBus.connect(this)
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                if (file.fileType === SlangFileType && source.openFiles.none { it != file && it.fileType === SlangFileType }) {
                    synchronized(lock) { resolver = null }
                }
            }
        })
        connection.subscribe(serverStatusChanged, Runnable {
            scope.launch(Dispatchers.EDT) {
                if (!project.isDisposed) {
                    for (file in FileEditorManager.getInstance(project).openFiles) {
                        if (file.fileType === SlangFileType) {
                            val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                            DaemonCodeAnalyzer.getInstance(project).restart(psi, this@ForwardDeclarationAnalysis)
                        }
                    }
                }
            }
        })
    }

    override fun dispose() = Unit

    fun targets(psi: PsiFile): Map<Int, Match> {
        val file = psi.virtualFile ?: return emptyMap()
        if (!file.isInLocalFileSystem || runningSlangClient(project) == null ||
            !FileEditorManager.getInstance(project).isFileOpen(file)) {
            return emptyMap()
        }
        val document = PsiDocumentManager.getInstance(project).getDocument(psi) ?: return emptyMap()
        if (!PsiDocumentManager.getInstance(project).isCommitted(document)) {
            return emptyMap()
        }
        val entry = synchronized(lock) {
            val revision = revision()
            val stamp = document.modificationStamp
            val previous = psi.getUserData(ENTRY)
            if (previous?.revision == revision && previous.stamp == stamp) {
                previous
            } else {
                previous?.task?.cancel()
                val current = resolver?.takeIf { it.revision == revision } ?: Resolver(revision).also { resolver = it }
                Entry(revision, stamp).also { next ->
                    psi.putUserData(ENTRY, next)
                    next.task = scope.launch(Dispatchers.Default) { refresh(psi, file, document, next, current) }
                }
            }
        }
        return entry.matches
    }

    private suspend fun refresh(psi: PsiFile, file: VirtualFile, document: Document, entry: Entry, resolver: Resolver) {
        // Commit-time highlighting can request a new revision on each keystroke.
        delay(150.milliseconds)
        val matches = try {
            resolver.resolve(file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LOG.debug("Forward declaration analysis unavailable", failure)
            emptyMap()
        }
        if (matches.isEmpty()) {
            return
        }
        withContext(Dispatchers.EDT) {
            if (psi.isValid && psi.getUserData(ENTRY) === entry &&
                revision() == entry.revision && document.modificationStamp == entry.stamp) {
                entry.matches = matches
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@ForwardDeclarationAnalysis)
            }
        }
    }

    private fun revision(): Revision = Revision(
        // A Slang dependency can become committed without another document change.
        slangPsi.modificationCount,
        indexing.modificationCount,
        sourceRevisions.sourceRevision(),
        externalEdits.get(),
    )

    /** Text and the document are local to inspection. Cached sites point only to their revision. */
    private class Snapshot(val version: SourceVersion, val document: Document, val text: CharSequence) {
        val header by lazy(LazyThreadSafetyMode.NONE) { ModuleDirectives.header(text) }
        val tokens by lazy(LazyThreadSafetyMode.NONE) { FunctionRedeclarations.tokenize(text) }
    }

    private data class DeclaredSymbol(val name: String, val offset: Int, val owners: List<String>)
    private data class Candidate(val source: SourceVersion, val symbol: DeclaredSymbol, val site: FunctionRedeclarations.Site) {
        val location: Location get() = Location(source, symbol.offset)
    }

    private data class Name(val owners: List<String>, val name: String)
    private data class FileData(
        val source: SourceVersion,
        val header: ModuleDirectives.Header?,
        val candidates: List<Candidate>,
        val unparsed: Set<Name>,
        val primary: VirtualFile?,
        val includes: Set<VirtualFile>,
    )

    private class Module(val files: Map<VirtualFile, FileData>) {
        var matches: Map<VirtualFile, Map<Int, Match>>? = null
    }

    private class PrimaryCandidates(val revision: IndexedSourceFiles.WordIndexRevision, val files: List<VirtualFile>)

    private inner class Resolver(val revision: Revision) {
        private val verification = project.service<NativeVerification>()
        private val mutex = Mutex()
        private val inspected = mutableMapOf<VirtualFile, FileData>()
        private val modules = mutableMapOf<VirtualFile, Module>()
        private val primaryCandidates = WeightedCache<String, PrimaryCandidates>(64L * 1024, 128)
        // Includes resolved by slangd can point outside the workspace and have their own editor buffers.
        // Access is guarded by the analysis lock; register a file before reading its document.
        val externalSources = mutableSetOf<VirtualFile>()

        suspend fun resolve(file: VirtualFile): Map<Int, Match> = mutex.withLock {
            if (!readAction { revision == revision() }) {
                return@withLock emptyMap()
            }
            // Concurrent editors share the same inspection and verification work for this revision.
            withTimeoutOrNull(8.seconds) {
                val origin = inspected[file] ?: run {
                    val snapshot = snapshot(file) ?: return@withTimeoutOrNull null
                    val macros = ProjectSettings.getInstance(project).sourceAnalysisSettings().predefinedMacros
                    if (macros.isEmpty() && snapshot.text.length <= MAX_PROTOTYPE_PROOF_CHARS &&
                        !mayJoinModuleParts.containsMatchIn(snapshot.text) &&
                        !FunctionRedeclarations.Scanner(snapshot.tokens).hasPrototype()
                    ) return@withTimeoutOrNull null

                    inspect(snapshot) ?: return@withTimeoutOrNull null
                }
                if (origin.candidates.isEmpty()) {
                    return@withTimeoutOrNull null
                }
                val module = relatedModule(origin)
                val matches = if (module == null) {
                    match(listOf(origin)).first
                } else {
                    module.matches ?: match(module.files.values).let { (matches, complete) ->
                        if (complete) {
                            module.matches = matches
                        }
                        matches
                    }
                }
                matches[file]
            }.orEmpty()
        }

        private suspend fun match(files: Collection<FileData>): Pair<Map<VirtualFile, Map<Int, Match>>, Boolean> {
            val unparsed = files.flatMapTo(hashSetOf(), FileData::unparsed)
            val byName = files.flatMap(FileData::candidates).groupBy { Name(it.symbol.owners, it.symbol.name) }
                .filter { (name, group) ->
                    name !in unparsed && group.any { !it.site.hasBody } && group.any { it.site.hasBody }
                }.values
            val (signatures, complete) = signatures(byName.flatten())
            val matches = mutableMapOf<VirtualFile, MutableMap<Int, Match>>()
            for (group in byName) {
                // A missing hover may be another declaration of the same overload.
                if (group.any { it !in signatures }) {
                    continue
                }
                for (overload in group.groupBy { signatures.getValue(it) }.values) {
                    val body = overload.singleOrNull { it.site.hasBody } ?: continue
                    val prototypes = overload.filterNot { it.site.hasBody }
                    if (prototypes.isEmpty()) {
                        continue
                    }
                    val declarationTargets = prototypes.map(Candidate::location)
                    val bodyTargets = listOf(body.location)
                    for ((source, _, site) in overload) {
                        val toBody = !site.hasBody
                        val targets = if (toBody) bodyTargets else declarationTargets
                        matches.getOrPut(source.file, ::mutableMapOf)[site.offset] = Match(toBody, targets)
                    }
                }
            }
            return matches to complete
        }

        private suspend fun relatedModule(origin: FileData): Module? {
            val file = origin.source.file
            val knownPrimary = origin.primary?.let { inspect(it) }
            if (knownPrimary != null) {
                return includedFrom(knownPrimary)?.takeIf { file in it.files }
            }
            val header = origin.header
            if (header?.primary != false) {
                return includedFrom(origin)
            }

            // Slang accepts a declared module name that differs from its filename. Confirm
            // membership by following the potential primary's server-resolved include edges.
            val name = header.name
            val index = readAction { IndexedSourceFiles.wordIndexRevision(project) }
            val known = primaryCandidates.getCurrent(name) { it.revision == index }?.files
            val candidates = known ?: IndexedSourceFiles.withWord(project, GlobalSearchScope.projectScope(project), name)
            val primaries = if (known == null) mutableListOf<VirtualFile>() else null
            var complete = true
            var found: Module? = null
            for (candidate in candidates) {
                val cached = inspected[candidate]
                val source = if (cached == null) snapshot(candidate) else null
                if (cached == null && source == null) {
                    // For example, an uncommitted candidate may become readable on a later pass.
                    complete = false
                    continue
                }
                val candidateHeader = cached?.header ?: source?.header
                if (candidateHeader?.primary != true || candidateHeader.name != name) {
                    continue
                }
                primaries?.add(candidate)
                val root = cached ?: inspect(checkNotNull(source)) ?: return null
                val module = includedFrom(root) ?: return null
                if (file in module.files) {
                    if (found != null) {
                        return null
                    }
                    found = module
                }
            }
            if (complete && primaries != null && index != null &&
                readAction { IndexedSourceFiles.wordIndexRevision(project) == index }) {
                val bytes = 192L + 2L * name.length + 16L * primaries.size
                primaryCandidates.put(name, PrimaryCandidates(index, primaries), bytes)
            }
            return found
        }

        private suspend fun includedFrom(root: FileData): Module? {
            val rootFile = root.source.file
            modules[rootFile]?.let { return it }
            val found = linkedMapOf(root.source.file to root)
            val pending = ArrayDeque(root.includes)
            while (pending.isNotEmpty()) {
                val file = pending.removeFirst()
                if (file in found) {
                    continue
                }
                val inspected = inspect(file) ?: return null
                found[file] = inspected
                pending.addAll(inspected.includes)
            }
            return Module(found).also { modules[rootFile] = it }
        }

        private suspend fun inspect(file: VirtualFile): FileData? =
            inspected[file] ?: snapshot(file)?.let { inspect(it) }

        private suspend fun snapshot(file: VirtualFile): Snapshot? = readAction {
            if (!projectFiles.isInContent(file)) {
                synchronized(lock) { externalSources.add(file) }
            }
            val document = committedDocument(file) ?: return@readAction null
            // A reloaded saved buffer can inherit the VFS stamp instead of the old document's stamp.
            val savedStamp = file.modificationStamp.takeUnless { FileDocumentManager.getInstance().isDocumentUnsaved(document) }
            Snapshot(SourceVersion(file, document.modificationStamp, savedStamp), document, document.immutableCharSequence)
        }

        private suspend fun inspect(snapshot: Snapshot): FileData? {
            val (file, stamp) = snapshot.version
            val document = snapshot.document
            val tokens = lazy(LazyThreadSafetyMode.NONE) { snapshot.tokens }
            val references = if ("__include" in snapshot.text || "implementing" in snapshot.text) {
                ModuleDirectives.references(tokens.value.iterator())
            } else {
                emptyList()
            }
            val positions: List<Position> = if (references.isEmpty()) {
                emptyList()
            } else {
                readAction {
                    if (document.modificationStamp != stamp) return@readAction null
                    references.map { getLsp4jPosition(document, it.offset) }
                } ?: return null
            }
            val (symbols, definitions) = verification.withSnapshot(file, document, stamp) { request ->
                val symbols = request.documentSymbols()?.nested ?: return@withSnapshot null
                val definitions: List<List<String>> = if (positions.isEmpty()) {
                    emptyList()
                } else {
                    request.send { server, identifier ->
                        val service = server.textDocumentService
                        buildList {
                            positions.forEachVerificationReply(REQUEST_WINDOW, send = { position ->
                                service.definition(DefinitionParams(identifier, position))
                            }) { _, reply ->
                                val targets = mapDefinitionLocations(reply) { uri, start, end ->
                                    uri.takeIf { start == end }
                                }.orEmpty()
                                add(targets)
                            }
                        }
                    } ?: return@withSnapshot null
                }
                symbols to definitions
            } ?: return null
            val declared = readAction {
                if (document.modificationStamp != stamp) return@readAction null
                declaredSymbols(snapshot, symbols)
            } ?: return null
            val sites = if (declared.isEmpty()) {
                emptyMap()
            } else {
                FunctionRedeclarations.atSymbols(tokens.value, declared.map(DeclaredSymbol::offset))
            }
            val unparsed = mutableSetOf<Name>()
            val functions = declared.mapNotNull { symbol ->
                val site = sites[symbol.offset]?.takeIf {
                    it.signature.name == symbol.name || it.signature.name == "operator${symbol.name}"
                }
                if (site == null) {
                    unparsed.add(Name(symbol.owners, symbol.name))
                    null
                } else {
                    Candidate(snapshot.version, symbol, site)
                }
            }
            var primary: VirtualFile? = null
            val includes = mutableSetOf<VirtualFile>()
            for ((reference, targets) in references.zip(definitions)) {
                val uri = targets.singleOrNull() ?: continue
                val resolved = DocumentUris.findLocalFile(uri)?.takeIf { it.fileType === SlangFileType } ?: continue
                if (reference.implementing) {
                    primary = resolved
                } else {
                    includes.add(resolved)
                }
            }
            val header = if (tokens.isInitialized()) ModuleDirectives.header(tokens.value.iterator()) else snapshot.header
            return FileData(snapshot.version, header, functions, unparsed, primary, includes).also { inspected[file] = it }
        }

        private suspend fun signatures(
            candidates: List<Candidate>,
        ): Pair<Map<Candidate, FunctionRedeclarations.Signature>, Boolean> {
            val signatures = mutableMapOf<Candidate, FunctionRedeclarations.Signature>()
            var complete = true
            for ((source, sites) in candidates.groupBy(Candidate::source)) {
                val offsets = sites.flatMap { (_, _, site) ->
                    val (_, offset, _, genericNames, parameterOffsets) = site
                    if (genericNames.isEmpty()) listOf(offset) else listOf(offset) + parameterOffsets.filterNotNull()
                }.distinct()
                val request = readAction {
                    val document = committedDocument(source.file)?.takeIf(source::matches) ?: return@readAction null
                    Triple(document, document.modificationStamp, offsets.map { getLsp4jPosition(document, it) })
                }
                if (request == null) {
                    complete = false
                    continue
                }
                val (document, stamp, positions) = request
                val replies = verification.request(source.file, document, stamp) { server, identifier ->
                    buildList {
                        positions.forEachVerificationReply(REQUEST_WINDOW, send = { position ->
                            server.textDocumentService.hover(HoverParams(identifier, position))
                        }) { _, reply ->
                            add(reply?.contents?.right?.value)
                        }
                    }
                }
                if (replies == null) {
                    complete = false
                    continue
                }
                val hovers = offsets.zip(replies).toMap()
                for (candidate in sites) {
                    val site = candidate.site
                    val (declared, offset, _, genericNames, parameterOffsets) = site
                    val hover = hovers[offset] ?: continue
                    val signature = if (genericNames.isEmpty()) {
                        val (name, _, _, parameters, result) =
                            FunctionRedeclarations.fromHover(hover, declared.name) ?: continue
                        declared.copy(name = name, parameters = parameters, result = result)
                    } else {
                        val parameters = parameterOffsets.mapNotNull { hovers[it] }
                        if (parameters.size != parameterOffsets.size) {
                            continue
                        }
                        FunctionRedeclarations.fromGenericHovers(site, hover, parameters) ?: continue
                    }
                    signatures[candidate] = signature
                }
            }
            return signatures to complete
        }
    }

    private fun committedDocument(file: VirtualFile): Document? {
        if (!file.isValid) return null
        val psi = PsiManager.getInstance(project).findFile(file) ?: return null
        val manager = PsiDocumentManager.getInstance(project)
        return manager.getDocument(psi)?.takeIf(manager::isCommitted)
    }

    private fun declaredSymbols(source: Snapshot, symbols: List<DocumentSymbol>): List<DeclaredSymbol> = buildList {
        fun walk(children: List<DocumentSymbol>, owners: List<String>) {
            for (symbol in children) {
                val position = symbol.selectionRange?.start ?: continue
                if (position.line !in 0..<source.document.lineCount || position.character < 0) {
                    continue
                }
                val start = source.document.getLineStartOffset(position.line)
                val end = source.document.getLineEndOffset(position.line)
                val offset = start + position.character
                if (symbol.kind in FUNCTION_KINDS) {
                    if (offset in start..<end && symbol.sourceNameEnd(source.text, offset) >= 0) {
                        add(DeclaredSymbol(symbol.name, offset, owners))
                    }
                } else if (symbol.children.isNotEmpty()) {
                    val childOwners = if (symbol.kind == SymbolKind.Namespace) {
                        owners + symbol.name.split('.')
                    } else {
                        owners + "${source.version.file.url}:$offset"
                    }
                    walk(symbol.children, childOwners)
                }
            }
        }
        walk(symbols, emptyList())
    }

    private companion object {
        val ENTRY = Key.create<Entry>("slang.forwardDeclarations")
        val LOG = Logger.getInstance(ForwardDeclarationAnalysis::class.java)
        val FUNCTION_KINDS = setOf(SymbolKind.Function, SymbolKind.Method, SymbolKind.Constructor, SymbolKind.Operator)
        const val REQUEST_WINDOW = 16
    }
}

private val mayJoinModuleParts = Regex("""[#\u0000]|%:|\\(?:[ \t]*\R|[0-7uUxX])|__include|implementing|syntax|__file_decl""")
private const val MAX_PROTOTYPE_PROOF_CHARS = 128 * 1024
