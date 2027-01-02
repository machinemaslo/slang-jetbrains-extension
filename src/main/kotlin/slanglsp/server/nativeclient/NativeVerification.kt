package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.checkCanceled
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.containers.ContainerUtil
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.DocumentSymbolReply
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.forEachUnsavedProjectSource
import slanglsp.compiler.CompilerLookups
import slanglsp.language.SlangFileType
import slanglsp.server.ServerConnection
import slanglsp.server.ServerSettings
import slanglsp.server.protocol.DocumentUris
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

@Service(Service.Level.PROJECT)
internal class NativeVerification internal constructor(
    private val project: Project,
    private val scope: CoroutineScope,
    private val idleTimeout: Duration,
) : Disposable {
    @Suppress("unused") // The project service container supplies these two arguments.
    constructor(project: Project, scope: CoroutineScope) : this(project, scope, 30.seconds)

    // Keep each snapshot stable until the caller's requests complete, without touching editor-owned sync.
    private val lock = Mutex()
    private val lifecycle = Any()
    private var connection: Connection? = null
    private var idleClose: Job? = null
    private var requestCache: RequestCache? = RequestCache()

    private val documentChanges = service<LocalSourceChanges>()
    private val projectSources = project.service<ProjectSlangChanges>()
    private val projectSettings = ProjectSettings.getInstance(project)

    suspend fun <T> request(
        file: VirtualFile,
        document: Document,
        stamp: Long,
        includePaths: Set<Path> = emptySet(),
        send: suspend (LanguageServer, TextDocumentIdentifier) -> T?,
    ): T? = withSnapshot(file, document, stamp, includePaths) { it.send(send) }

    class SnapshotRequest(
        val revision: Any,
        private val identifier: TextDocumentIdentifier,
        private val fileName: String,
        private val connect: suspend () -> HeadlessSlangSession?,
        private val symbols: suspend (SnapshotRequest) -> DocumentSymbolReply?,
        private val definition: (Int) -> List<Location>?,
        private val remember: suspend (Int, List<Location>) -> Unit,
    ) {
        suspend fun <T> send(request: suspend (LanguageServer, TextDocumentIdentifier) -> T?): T? {
            val server = connect()?.server ?: return null
            return AnalysisTiming.start("verification server requests", fileName).use {
                request(server, identifier)
            }
        }

        suspend fun semanticTokens(): Pair<SemanticTokensLegend, List<Int>>? {
            val session = connect() ?: return null
            val provider = session.capabilities.semanticTokensProvider ?: return null
            val full = provider.full ?: return null
            if (full.isLeft && full.left != true) return null
            val tokens = session.server.textDocumentService.semanticTokensFull(SemanticTokensParams(identifier)).await()
            return provider.legend to (tokens?.data ?: return null)
        }

        suspend fun documentSymbols(): DocumentSymbolReply? = symbols(this)

        fun cachedDefinition(offset: Int): List<Location>? = definition(offset)

        suspend fun rememberDefinition(offset: Int, targets: List<Location>) {
            remember(offset, targets)
        }
    }

    suspend fun <T> withSnapshot(
        file: VirtualFile,
        document: Document,
        stamp: Long,
        includePaths: Set<Path> = emptySet(),
        use: suspend (SnapshotRequest) -> T?,
    ): T? = lock.withLock {
        try {
            useSnapshot(file, document, stamp, includePaths, use)
        } finally {
            closeWhenIdle()
        }
    }

    private suspend fun <T> useSnapshot(
        file: VirtualFile,
        document: Document,
        stamp: Long,
        includePaths: Set<Path>,
        use: suspend (SnapshotRequest) -> T?,
    ): T? {
        if (project.isDisposed || !ProjectTrust.isTrusted(project)) {
            return null
        }
        val cache = synchronized(lifecycle) { requestCache } ?: return null

        val snapshot = readAction {
            AnalysisTiming.start("verification snapshot", file.name).use {
                snapshot(cache, file, document, stamp, includePaths)
            }
        } ?: return null

        // A cache hit needs only revision identities. Capture text when a server document needs opening.
        val revision = snapshot.revision
        val workspace = snapshot.workspace
        val proof by lazy {
            file.isValid && file.fileType === SlangFileType && file.name.endsWith(".slang", ignoreCase = true) &&
                file.canonicalPath == file.path && revision.settings.predefinedMacros.isEmpty() &&
                snapshot.target.hasNoFileLookups()
        }
        suspend fun selfContained(): Boolean = readAction { proof }

        fun definitions(): DefinitionReplyCache? = synchronized(lifecycle) {
            connection?.takeIf {
                requestCache === cache && it.root == revision.root &&
                    it.settings == revision.settings && it.session.isAlive
            }?.definitionReplies
        }

        val request = SnapshotRequest(
            revision to workspace.vfs, TextDocumentIdentifier(revision.uri), file.name,
            connect = connect@ {
                val active = session(cache, revision.root, revision.settings) ?: return@connect null
                val server = active.session.server
                val refresh = active.workspace?.let { it != workspace } == true
                val synced = try {
                    active.documents.synchronize(
                        server.textDocumentService, snapshot.documents, revision.uri, snapshot.target, refresh,
                    )
                } catch (failure: Exception) {
                    active.definitionReplies?.clear()
                    throw failure
                }
                if (!synced) {
                    return@connect null
                }
                active.workspace = workspace
                active.noteTargetDirectory(snapshot.directory)
                snapshot.includeDirectories.forEach(active::noteTargetDirectory)
                active.session
            },
            symbols = { documentSymbols(cache, revision, workspace.vfs, document, it, ::selfContained) },
            definition = { offset ->
                cache.localDefinitions.get(revision, offset, workspace.vfs)
                    ?: definitions()?.get(revision, offset, workspace.vfs)
            },
            remember = { offset, targets ->
                if (definitionsStayInDocument(revision.uri, targets) && selfContained()) {
                    cache.localDefinitions.remember(revision, offset, targets, null)
                } else {
                    definitions()?.remember(revision, offset, targets, workspace.vfs)
                }
            },
        )
        val result = try {
            use(request)
        } finally {
            // A closed target may have no other strong owner while its text is sent.
            Reference.reachabilityFence(document)
        }
        return synchronized(lifecycle) {
            result.takeIf { requestCache === cache && revision.settings == projectSettings.sourceAnalysisSettings() }
        }
    }

    private fun definitionsStayInDocument(uri: String, targets: List<Location>): Boolean {
        if (targets.isEmpty()) return false
        if (targets.all { it.uri == uri }) return true

        // Slangd can percent-encode a Windows drive separator that the request URI leaves literal.
        val normalized = DocumentUris.normalizeUri(uri) ?: return false
        return targets.all { it.uri == uri || DocumentUris.normalizeUri(it.uri) == normalized }
    }

    private suspend fun documentSymbols(
        cache: RequestCache,
        revision: ReplyRevision,
        vfs: Long,
        document: Document,
        request: SnapshotRequest,
        selfContained: suspend () -> Boolean,
    ): DocumentSymbolReply? {
        val replies = cache.symbolReplies
        val uri = revision.uri
        replies.get(uri, revision, vfs)?.let { return it }
        val reply = request.send { server, identifier ->
            server.textDocumentService.documentSymbol(DocumentSymbolParams(identifier)).await()
        } ?: return null
        val nested = reply.mapNotNull { it.right }
        val symbols = DocumentSymbolReply(
            nested,
            allHierarchical = nested.size == reply.size,
            declarationFactsBudget = MAX_DECLARATION_FACT_BYTES_PER_REPLY,
        )
        val local = symbols.allHierarchical && nested.isNotEmpty() && selfContained()
        replies.remember(uri, revision, symbols, document, revision.target.stamp, if (local) null else vfs)
        return symbols
    }

    private fun snapshot(
        cache: RequestCache,
        file: VirtualFile,
        document: Document,
        stamp: Long,
        includePaths: Set<Path>,
    ): RequestSnapshot? {
        if (!file.isValid || !file.isInLocalFileSystem || document.modificationStamp != stamp) {
            return null
        }
        val index = ProjectFileIndex.getInstance(project)
        val path = file.toNioPath()
        val uri = path.toUri().toASCIIString()
        val root = project.basePath?.let(Path::of)
            ?: index.getContentRootForFile(file)?.takeIf { it.isInLocalFileSystem }?.toNioPath()
            ?: path.parent
        val revision = documentRevision()
        val overlays = sources(cache, revision, index)
        val includes = unsavedIncludes(includePaths, overlays.documents)
        val documents = if (includes.isEmpty()) overlays.documents else overlays.documents + includes
        val overlayRevision = if (includes.isEmpty()) overlays.version else overlays.version to includes.mapValues { it.value.version }
        val target = documents[uri]?.takeIf { it.matches(document, stamp) } ?: Source(document)
        val replyRevision = ReplyRevision(
            uri, root, target.version, file.modificationStamp, revision.workspace.environment, overlayRevision,
            ServerSettings.semanticGeneration(project), projectSettings.sourceAnalysisSettings(),
        )
        val includeDirectories = includes.keys.mapNotNull { Path.of(URI.create(it)).parent }
        return RequestSnapshot(replyRevision, revision.workspace, path.parent, target, documents, includeDirectories)
    }

    private fun unsavedIncludes(paths: Set<Path>, projectDocuments: Map<String, Source>): Map<String, Source> {
        if (paths.isEmpty()) return emptyMap()

        val documents = FileDocumentManager.getInstance()
        if (documents.unsavedDocuments.isEmpty()) return emptyMap()

        val files = LocalFileSystem.getInstance()
        return buildMap {
            for (path in paths) {
                ProgressManager.checkCanceled()
                // VFS expands Windows short names. Keep the include's spelling on the wire so
                // slangd can find the opened buffer when it resolves that include.
                val file = files.findFileByNioFile(path)?.takeIf { it.isValid } ?: continue
                val document = documents.getCachedDocument(file) ?: continue
                if (!documents.isDocumentUnsaved(document)) continue

                val uri = path.toUri().toASCIIString()
                if (uri !in projectDocuments) put(uri, Source(document))
            }
        }
    }

    private fun documentRevision() = DocumentRevision(
        WorkspaceRevision(
            VirtualFileManager.getInstance().modificationCount,
            WorkspaceEnvironment(
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount,
                ProjectRootModificationTracker.getInstance(project).modificationCount,
                documentChanges.fileTypeRevision,
            ),
        ),
        projectSources.projectDocumentRevision,
    )

    private fun sources(cache: RequestCache, revision: DocumentRevision, index: ProjectFileIndex): ProjectDocuments {
        val previous = cache.projectDocuments
        if (previous?.revision == revision) {
            return previous
        }

        val unchanged = previous?.takeIf {
            it.revision.workspace.environment == revision.workspace.environment && it.revision.edits == revision.edits &&
                it.hasSameBuffers(index)
        }
        val current = unchanged?.copy(revision = revision) ?: rebuildSources(previous, revision, index)
        val sameOverlays = previous?.version === current.version
        if (!sameOverlays || previous.revision.workspace != revision.workspace) {
            // Only replies proven independent of file lookup survive saved content changes.
            synchronized(lifecycle) {
                val active = connection?.takeIf { requestCache === cache }
                if (sameOverlays) {
                    active?.definitionReplies?.discardDiskDependent()
                } else {
                    active?.definitionReplies?.clear()
                }
            }
            if (sameOverlays) {
                cache.symbolReplies.discardDiskDependent()
            } else {
                cache.symbolReplies.clear()
                cache.localDefinitions.clear()
            }
        }
        return current.also { cache.projectDocuments = it }
    }

    private fun rebuildSources(
        previous: ProjectDocuments?,
        revision: DocumentRevision,
        index: ProjectFileIndex,
    ): ProjectDocuments {
        val files = mutableMapOf<VirtualFile, Source>()
        val documents = buildMap {
            // A closed candidate may import a file whose current contents exist only in memory.
            forEachUnsavedProjectSource(index) { file, document ->
                val uri = file.toNioPath().toUri().toASCIIString()
                val source = previous?.documents?.get(uri)?.takeIf { it.matches(document, document.modificationStamp) }
                    ?: Source(document)
                files[file] = source
                put(uri, source)
            }
        }
        // Keep the overlay identity when its buffers and workspace membership are the same.
        val unchanged = previous?.takeIf {
            it.revision.workspace.environment == revision.workspace.environment && it.documents == documents
        }
        return ProjectDocuments(revision, files, unchanged?.documents ?: documents, unchanged?.version ?: Any())
    }

    /** Tracks the documents sent to one session. Access is serialized by the verification mutex. */
    internal class DocumentSync {
        private val reported = mutableMapOf<String, DocumentVersion>()
        private var projectDocuments: WeakReference<Map<String, Source>>? = null
        private var targetUri: String? = null

        suspend fun synchronize(
            service: TextDocumentService,
            documents: Map<String, Source>,
            uri: String,
            target: Source,
            refreshTarget: Boolean = false,
        ): Boolean {
            val previousTarget = targetUri
            val sameDocuments = projectDocuments?.get() === documents
            if (!refreshTarget && sameDocuments && previousTarget == uri && reported[uri] == target.version) {
                return true
            }

            val closing = mutableListOf<String>()
            val opening = linkedMapOf<String, Source>()
            fun openIfChanged(uri: String, source: Source) {
                if (reported[uri] != source.version) {
                    opening[uri] = source
                }
            }

            if (sameDocuments) {
                val restoreUri = previousTarget?.takeUnless { it == uri }
                if (restoreUri != null) {
                    val restore = documents[restoreUri]
                    if (reported[restoreUri] != restore?.version) {
                        closing.add(restoreUri)
                        if (restore != null) {
                            openIfChanged(restoreUri, restore)
                        }
                    }
                }
                if (reported[uri]?.let { it != target.version } == true) closing.add(uri)
            } else {
                for ((openUri, version) in reported) {
                    val next = if (openUri == uri) target else documents[openUri]
                    if (version != next?.version) {
                        closing.add(openUri)
                    }
                }
                for ((openUri, source) in documents) {
                    openIfChanged(openUri, if (openUri == uri) target else source)
                }
            }
            if (refreshTarget && reported[uri] == target.version) {
                // A saved dependency can change without altering any of the overlay documents.
                closing.add(uri)
                opening[uri] = target
            } else {
                openIfChanged(uri, target)
            }

            // Read only the sources that need sending, at the versions captured for this request.
            val texts = if (opening.isEmpty()) {
                emptyList()
            } else {
                readAction { opening.values.map { it.text() ?: return@readAction null } } ?: return false
            }

            // A partial send must fall back to reconciling all reported documents on retry.
            projectDocuments = null
            for (openUri in closing) {
                service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(openUri)))
                reported.remove(openUri)
            }
            for ((index, entry) in opening.entries.withIndex()) {
                val (openUri, source) = entry
                val item = TextDocumentItem(openUri, "slang", 1, texts[index].toString())
                service.didOpen(DidOpenTextDocumentParams(item))
                reported[openUri] = source.version
            }
            targetUri = uri
            projectDocuments = WeakReference(documents)
            return true
        }
    }

    private suspend fun session(cache: RequestCache, root: Path, settings: SourceAnalysisSettings): Connection? {
        synchronized(lifecycle) {
            if (requestCache !== cache) {
                return null
            }

            idleClose?.cancel()
            idleClose = null
            val previous = connection
            if (previous != null && previous.settings == settings && previous.root == root && previous.session.isAlive) {
                return previous
            }
            previous?.session?.close()
            connection = null
        }

        return withTimeoutOrNull(8.seconds) {
            withContext(Dispatchers.IO) {
                val executable = checkNotNull(ServerConnection.findExecutable(project, settings)) {
                    SlangBundle.message("server.not.found")
                }
                check(root.isDirectory()) { "Slang workspace is not a directory: $root" }
                val started = HeadlessSlangSession.start(executable, root, project.name, settings.serverConfiguration())

                synchronized(lifecycle) {
                    if (requestCache !== cache) {
                        started.close()
                        null
                    } else {
                        Connection(root, settings, started).also { connection = it }
                    }
                }
            }
        }
    }

    private fun closeWhenIdle() {
        synchronized(lifecycle) {
            val active = connection ?: return
            if (idleClose != null) return

            idleClose = scope.launch(Dispatchers.IO) {
                delay(idleTimeout)
                val timer = coroutineContext.job
                lock.withLock {
                    val expired = synchronized(lifecycle) expire@ {
                        if (idleClose !== timer || connection !== active) return@expire null

                        idleClose = null
                        connection = null
                        requestCache?.symbolReplies?.discardDiskDependent()
                        active
                    }
                    expired?.session?.close()
                }
            }
        }
    }

    fun reset() {
        synchronized(lifecycle) {
            if (requestCache != null) requestCache = RequestCache()
            closeConnection()
        }
        ServerSettings.invalidateAnalysis(project)
    }

    override fun dispose() {
        synchronized(lifecycle) {
            requestCache = null
            closeConnection()
        }
    }

    private fun closeConnection() {
        idleClose?.cancel()
        idleClose = null
        connection?.session?.close()
        connection = null
    }

    private data class RequestSnapshot(
        val revision: ReplyRevision,
        val workspace: WorkspaceRevision,
        val directory: Path,
        val target: Source,
        val documents: Map<String, Source>,
        val includeDirectories: List<Path>,
    )
    private data class ReplyRevision(
        val uri: String,
        val root: Path,
        val target: DocumentVersion,
        val targetFileStamp: Long,
        val environment: WorkspaceEnvironment,
        val overlays: Any,
        val settingsStamp: Long,
        val settings: SourceAnalysisSettings,
    )
    private data class WorkspaceEnvironment(val structure: Long, val roots: Long, val fileTypes: Long)
    private data class WorkspaceRevision(val vfs: Long, val environment: WorkspaceEnvironment)
    private data class DocumentRevision(val workspace: WorkspaceRevision, val edits: Long)
    private data class ProjectDocuments(
        val revision: DocumentRevision,
        private val files: Map<VirtualFile, Source>,
        val documents: Map<String, Source>,
        val version: Any,
    ) {
        fun hasSameBuffers(index: ProjectFileIndex): Boolean {
            // If multiple files share a URI, rebuilding preserves the dirty-buffer list's precedence.
            if (files.size != documents.size) return false

            var count = 0
            // Even a disk-only revision can remove a dirty buffer, for example on reload.
            forEachUnsavedProjectSource(index) { file, document ->
                if (files[file]?.matches(document, document.modificationStamp) != true) return false
                count++
            }
            return count == files.size
        }
    }

    private class Connection(val root: Path, val settings: SourceAnalysisSettings, val session: HeadlessSlangSession) {
        val documents = DocumentSync()
        var workspace: WorkspaceRevision? = null
        var definitionReplies: DefinitionReplyCache? = DefinitionReplyCache()
            private set
        private val targetDirectories = hashSetOf<Path>()

        fun noteTargetDirectory(directory: Path) {
            val replies = definitionReplies ?: return
            if (!settings.enableSearchingSubDirectoriesOfWorkspace || !targetDirectories.add(directory)) return

            // Opening a document can add its parent to slangd's ordered workspace search paths.
            if (targetDirectories.size > MAX_TRACKED_TARGET_DIRECTORIES) {
                definitionReplies = null
                targetDirectories.clear()
            } else {
                replies.clear()
            }
        }
    }

    /** A reset detaches this state even while a request still holds the verification mutex. */
    private class RequestCache {
        var projectDocuments: ProjectDocuments? = null
        val symbolReplies = SymbolReplyCache()
        // Proven document-local definitions remain valid across idle session shutdown.
        val localDefinitions = DefinitionReplyCache(MAX_DEFINITION_REPLY_BYTES / 4)
    }

    /** Successful batch verification replies for this connection, before any caller-specific repair. */
    internal class DefinitionReplyCache(byteBudget: Long = MAX_DEFINITION_REPLY_BYTES) {
        private data class Key(val revision: Any, val offset: Int)
        private class Entry(val targets: List<Target>, val vfs: Long?)

        private class Target(location: Location) {
            private val uri: String = location.uri
            private val startLine = location.range.start.line
            private val startColumn = location.range.start.character
            private val endLine = location.range.end.line
            private val endColumn = location.range.end.character

            fun location(): Location =
                Location(uri, Range(Position(startLine, startColumn), Position(endLine, endColumn)))
        }

        private val replies = WeightedCache<Key, Entry>(byteBudget)

        fun get(revision: Any, offset: Int, vfs: Long? = null): List<Location>? =
            replies.getCurrent(Key(revision, offset)) { it.vfs == null || it.vfs == vfs }?.targets?.map(Target::location)

        fun remember(revision: Any, offset: Int, targets: List<Location>, vfs: Long? = null) {
            // An empty reply can mean the server was unable to resolve the request. Retry it later.
            if (targets.isEmpty() || targets.size > MAX_LOCATIONS_PER_REPLY) {
                return
            }
            val weight = 512L + targets.sumOf { 96L + 2L * it.uri.length }
            replies.put(Key(revision, offset), Entry(targets.map(::Target), vfs), weight)
        }

        fun discardDiskDependent() = replies.removeEntriesMatching { _, entry -> entry.vfs != null }

        fun clear() = replies.clear()
    }

    /** Access is serialized by the verification mutex, including across requests for different files. */
    internal class SymbolReplyCache(private val byteBudget: Long = MAX_SYMBOL_TREE_BYTES) {
        private class Entry(val revision: Any, val reply: DocumentSymbolReply, val vfs: Long?)

        private val entries = WeightedCache<String, Entry>(byteBudget, MAX_SYMBOL_REPLIES)

        fun get(uri: String, revision: Any, vfs: Long? = null): DocumentSymbolReply? =
            entries.getCurrent(uri) { it.revision == revision && (it.vfs == null || it.vfs == vfs) }?.reply

        suspend fun remember(
            uri: String, revision: Any, reply: DocumentSymbolReply, document: Document, stamp: Long, vfs: Long? = null,
        ) {
            // Navigation can use a mixed reply, while strict batch consumers need to retry it.
            if (!reply.allHierarchical) {
                return
            }
            val bytes = estimateBytes(uri, reply.nested) ?: return
            if (!readAction { document.modificationStamp == stamp }) {
                return
            }

            entries.put(uri, Entry(revision, reply, vfs), bytes)
        }

        fun discardDiskDependent() = entries.removeEntriesMatching { _, entry -> entry.vfs != null }

        fun clear() = entries.clear()

        private suspend fun estimateBytes(uri: String, symbols: List<DocumentSymbol>): Long? {
            // Include the reply, revision, map entry and URI. Use UTF-16 for string storage.
            var bytes = 512L + 2L * uri.length
            if (bytes > byteBudget) {
                return null
            }

            // Walk one sibling list at a time so a wide tree doesn't require a second copy of its references.
            val pending = ArrayDeque<Iterator<DocumentSymbol?>>()
            pending.addLast(symbols.iterator())
            while (pending.isNotEmpty()) {
                val siblings = pending.last()
                if (!siblings.hasNext()) {
                    pending.removeLast()
                    continue
                }
                checkCanceled()
                val symbol = siblings.next() ?: return null
                // Include ranges, string headers and list storage. The reply budgets derived facts separately.
                bytes += 384L + 2L * symbol.name.orEmpty().length + 2L * symbol.detail.orEmpty().length +
                    16L * (symbol.tags?.size ?: 0)
                if (bytes > byteBudget) {
                    return null
                }
                val children = symbol.children
                if (!children.isNullOrEmpty()) {
                    pending.addLast(children.iterator())
                }
            }
            return bytes
        }
    }

    internal data class DocumentVersion(val identity: Any, val stamp: Long)

    /** A cached source revision does not keep its editor buffer alive. */
    internal class Source(document: Document) {
        val version = DocumentVersion(documentIdentity(document), document.modificationStamp)
        private val document = WeakReference(document)

        fun matches(document: Document, stamp: Long): Boolean =
            this.document.get() === document && version.stamp == stamp

        fun text(): CharSequence? = document.get()?.takeIf { it.modificationStamp == version.stamp }?.immutableCharSequence

        /** Called under read access. Retain the text-only proof across verification windows. */
        fun hasNoFileLookups(): Boolean {
            val current = document.get()?.takeIf { it.modificationStamp == version.stamp } ?: return false
            lookupProofs[current]?.takeIf { it.stamp == version.stamp }?.let { return it.noFileLookups }

            val noFileLookups = CompilerLookups.hasNoFileLookups(current.immutableCharSequence, MAX_LOOKUP_PROOF_CHARS)
            lookupProofs[current] = LookupProof(version.stamp, noFileLookups)
            return noFileLookups
        }
    }
}

private const val MAX_SYMBOL_REPLIES = 32
private const val MAX_LOOKUP_PROOF_CHARS = 256 * 1024
// The original 16 MiB budget is split between raw trees and the facts they can own.
private const val MAX_SYMBOL_TREE_BYTES = 12L * 1024 * 1024
private const val MAX_DECLARATION_FACT_BYTES_PER_REPLY = 4L * 1024 * 1024 / MAX_SYMBOL_REPLIES
private const val MAX_DEFINITION_REPLY_BYTES = 2L * 1024 * 1024
private const val MAX_LOCATIONS_PER_REPLY = 32
private const val MAX_TRACKED_TARGET_DIRECTORIES = 1024
private val documentIdentityKey = Key.create<Any>("slang.verification.documentIdentity")
private val lookupProofs = ContainerUtil.createConcurrentWeakMap<Document, LookupProof>()

private class LookupProof(val stamp: Long, val noFileLookups: Boolean)

private fun documentIdentity(document: Document): Any = document.getUserData(documentIdentityKey) ?: synchronized(documentIdentityKey) {
    document.getUserData(documentIdentityKey) ?: Any().also { document.putUserData(documentIdentityKey, it) }
}
