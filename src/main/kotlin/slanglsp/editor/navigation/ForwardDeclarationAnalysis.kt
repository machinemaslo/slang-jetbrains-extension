package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.SymbolKind
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangFileType
import slanglsp.server.ServerSettings
import slanglsp.server.nativeclient.NativeVerification
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.server.nativeclient.serverStatusChanged
import slanglsp.server.protocol.DocumentUris

/** Uses the compiler's active scopes, include resolution and displayed types to verify gutter targets. */
@Service(Service.Level.PROJECT)
internal class ForwardDeclarationAnalysis(private val project: Project, private val scope: CoroutineScope) : Disposable {
    data class Location(val file: VirtualFile, val offset: Int, val stamp: Long)
    data class Match(val toBody: Boolean, val locations: List<Location>)

    private data class Revision(val psi: Long, val structure: Long, val settings: Long, val document: Long)
    private class Entry(val revision: Revision) {
        @Volatile
        var matches: Map<Int, Match> = emptyMap()
        var task: Job? = null
    }

    private val lock = Any()

    init {
        project.messageBus.connect(this).subscribe(serverStatusChanged, Runnable {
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
        val revision = revision(document)
        val entry = synchronized(lock) {
            val previous = psi.getUserData(ENTRY)
            if (previous?.revision == revision) {
                previous
            } else {
                previous?.task?.cancel()
                Entry(revision).also { next ->
                    psi.putUserData(ENTRY, next)
                    next.task = scope.launch(Dispatchers.Default) { refresh(psi, file, document, next) }
                }
            }
        }
        return entry.matches
    }

    private suspend fun refresh(psi: PsiFile, file: VirtualFile, document: Document, entry: Entry) {
        // Commit-time highlighting can request a new revision on each keystroke.
        delay(150.milliseconds)
        val matches = try {
            withTimeoutOrNull(8.seconds) { Resolver().resolve(file) }.orEmpty()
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
            if (psi.isValid && psi.getUserData(ENTRY) === entry && revision(document) == entry.revision) {
                entry.matches = matches
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@ForwardDeclarationAnalysis)
            }
        }
    }

    private fun revision(document: Document): Revision = Revision(
        PsiModificationTracker.getInstance(project).modificationCount,
        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount,
        ServerSettings.analysisGeneration(project),
        document.modificationStamp,
    )

    private data class Snapshot(val file: VirtualFile, val document: Document, val stamp: Long, val text: String)
    private data class DeclaredSymbol(val name: String, val offset: Int, val owners: List<String>)
    private data class Candidate(val source: Snapshot, val symbol: DeclaredSymbol, val site: FunctionRedeclarations.Site) {
        val location: Location get() = Location(source.file, symbol.offset, source.stamp)
    }

    private data class Name(val owners: List<String>, val name: String)
    private data class FileData(
        val source: Snapshot,
        val candidates: List<Candidate>,
        val unparsed: Set<Name>,
        val primary: VirtualFile?,
        val includes: Set<VirtualFile>,
    )

    private inner class Resolver {
        private val verification = project.service<NativeVerification>()
        private val inspected = mutableMapOf<VirtualFile, FileData?>()

        suspend fun resolve(file: VirtualFile): Map<Int, Match> {
            val origin = inspect(file) ?: return emptyMap()
            if (origin.candidates.isEmpty()) {
                return emptyMap()
            }
            val module = relatedFiles(origin)
            val unparsed = module.flatMapTo(hashSetOf(), FileData::unparsed)
            val byName = module.flatMap(FileData::candidates).groupBy { Name(it.symbol.owners, it.symbol.name) }
                .filter { (name, group) ->
                    name !in unparsed && group.any { it.source.file == file } &&
                        group.any { !it.site.hasBody } && group.any { it.site.hasBody }
                }.values
            val signatures = signatures(byName.flatten())
            return buildMap {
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
                        for (candidate in overload.filter { it.source.file == file }) {
                            val targets = if (candidate.site.hasBody) prototypes else listOf(body)
                            put(candidate.site.offset, Match(!candidate.site.hasBody, targets.map(Candidate::location)))
                        }
                    }
                }
            }
        }

        private suspend fun relatedFiles(origin: FileData): Collection<FileData> {
            val file = origin.source.file
            val knownPrimary = origin.primary?.let { inspect(it) }
            if (knownPrimary != null) {
                return includedFrom(knownPrimary)?.takeIf { file in it }?.values ?: listOf(origin)
            }
            val header = ModuleDirectives.header(origin.source.text)
            if (header?.primary != false) {
                return includedFrom(origin)?.values ?: listOf(origin)
            }

            // Slang accepts a declared module name that differs from its filename. Confirm
            // membership by following the potential primary's server-resolved include edges.
            val candidates = IndexedSourceFiles.withWord(project, GlobalSearchScope.projectScope(project), header.name)
            var found: Collection<FileData>? = null
            for (candidate in candidates) {
                val source = snapshot(candidate) ?: continue
                val candidateHeader = ModuleDirectives.header(source.text)
                if (candidateHeader?.primary != true || candidateHeader.name != header.name) {
                    continue
                }
                val root = inspect(candidate) ?: return listOf(origin)
                val module = includedFrom(root) ?: return listOf(origin)
                if (file in module) {
                    if (found != null) {
                        return listOf(origin)
                    }
                    found = module.values
                }
            }
            return found ?: listOf(origin)
        }

        private suspend fun includedFrom(root: FileData): Map<VirtualFile, FileData>? {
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
            return found
        }

        private suspend fun inspect(file: VirtualFile): FileData? {
            if (inspected.containsKey(file)) {
                return inspected[file]
            }
            val data = snapshot(file)?.let { inspect(it) }
            inspected[file] = data
            return data
        }

        private suspend fun inspect(source: Snapshot): FileData? {
            val references = ModuleDirectives.references(source.text)
            val positions = readAction {
                if (source.document.modificationStamp != source.stamp) {
                    return@readAction null
                }
                references.map { getLsp4jPosition(source.document, it.offset) }
            } ?: return null
            val (symbols, definitions) = verification.request(source.file, source.document, source.stamp) { server, document ->
                val service = server.textDocumentService
                val symbols = service.documentSymbol(DocumentSymbolParams(document)).await()
                    ?.mapNotNull { it.right } ?: return@request null
                val definitions = positions.chunked(REQUEST_WINDOW).flatMap { window ->
                    window.map { service.definition(DefinitionParams(document, it)) }.awaitResponses().map { reply ->
                        when {
                            reply == null -> emptyList()
                            reply.isLeft -> reply.left.mapNotNull { location ->
                                location.uri.takeIf { location.range?.let { it.start != null && it.start == it.end } == true }
                            }
                            else -> reply.right.mapNotNull { link ->
                                link.targetUri.takeIf {
                                    link.targetSelectionRange?.let { range -> range.start != null && range.start == range.end } == true
                                }
                            }
                        }
                    }
                }
                symbols to definitions
            } ?: return null
            val declared = readAction {
                declaredSymbols(source, symbols).takeIf { source.document.modificationStamp == source.stamp }
            } ?: return null
            val sites = FunctionRedeclarations.atSymbols(source.text, declared.map(DeclaredSymbol::offset))
            val unparsed = mutableSetOf<Name>()
            val functions = declared.mapNotNull { symbol ->
                val site = sites[symbol.offset]?.takeIf {
                    it.signature.name == symbol.name || it.signature.name == "operator${symbol.name}"
                }
                if (site == null) {
                    unparsed.add(Name(symbol.owners, symbol.name))
                    null
                } else {
                    Candidate(source, symbol, site)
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
            return FileData(source, functions, unparsed, primary, includes)
        }

        private suspend fun signatures(candidates: List<Candidate>): Map<Candidate, FunctionRedeclarations.Signature> = buildMap {
            for ((source, sites) in candidates.groupBy(Candidate::source)) {
                val offsets = sites.flatMap { candidate ->
                    val site = candidate.site
                    if (site.genericNames.isEmpty()) listOf(site.offset) else listOf(site.offset) + site.parameterOffsets.filterNotNull()
                }.distinct()
                val positions = readAction {
                    if (source.document.modificationStamp == source.stamp) {
                        offsets.map { getLsp4jPosition(source.document, it) }
                    } else {
                        null
                    }
                } ?: continue
                val replies = verification.request(source.file, source.document, source.stamp) { server, identifier ->
                    positions.chunked(REQUEST_WINDOW).flatMap { window ->
                        window.map { server.textDocumentService.hover(HoverParams(identifier, it)) }
                            .awaitResponses().map { it?.contents?.right?.value }
                    }
                } ?: continue
                val hovers = offsets.zip(replies).toMap()
                for (candidate in sites) {
                    val site = candidate.site
                    val hover = hovers[site.offset] ?: continue
                    val signature = if (site.genericNames.isEmpty()) {
                        val canonical = FunctionRedeclarations.fromHover(hover, site.signature.name) ?: continue
                        site.signature.copy(name = canonical.name, parameters = canonical.parameters, result = canonical.result)
                    } else {
                        val parameters = site.parameterOffsets.mapNotNull { hovers[it] }
                        if (parameters.size != site.parameterOffsets.size) {
                            continue
                        }
                        FunctionRedeclarations.fromGenericHovers(site, hover, parameters) ?: continue
                    }
                    put(candidate, signature)
                }
            }
        }

        private suspend fun <T> List<CompletableFuture<T>>.awaitResponses(): List<T> {
            try {
                return map { it.await() }
            } finally {
                filterNot { it.isDone }.forEach { it.cancel(true) }
            }
        }
    }

    private suspend fun snapshot(file: VirtualFile): Snapshot? = readAction {
        if (!file.isValid) return@readAction null
        val psi = PsiManager.getInstance(project).findFile(file) ?: return@readAction null
        val manager = PsiDocumentManager.getInstance(project)
        val document = manager.getDocument(psi)?.takeIf(manager::isCommitted) ?: return@readAction null
        Snapshot(file, document, document.modificationStamp, document.text)
    }

    private fun declaredSymbols(source: Snapshot, symbols: List<DocumentSymbol>): List<DeclaredSymbol> = buildList {
        fun walk(children: List<DocumentSymbol>, owners: List<String>) {
            for (symbol in children) {
                val position = symbol.selectionRange.start
                if (position.line !in 0..<source.document.lineCount || position.character < 0) {
                    continue
                }
                val start = source.document.getLineStartOffset(position.line)
                val end = source.document.getLineEndOffset(position.line)
                val offset = start + position.character
                if (symbol.kind in FUNCTION_KINDS) {
                    if (offset < end && source.text.startsWith(symbol.name, offset)) {
                        add(DeclaredSymbol(symbol.name, offset, owners))
                    }
                } else if (symbol.children.isNotEmpty()) {
                    val childOwners = if (symbol.kind == SymbolKind.Namespace) {
                        owners + symbol.name.split('.')
                    } else {
                        owners + "${source.file.url}:$offset"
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
