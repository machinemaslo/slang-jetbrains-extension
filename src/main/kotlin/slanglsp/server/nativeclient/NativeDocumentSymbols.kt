package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.platform.lsp.api.getClients
import com.intellij.psi.util.PsiModificationTracker
import java.lang.ref.SoftReference
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DocumentSymbolParams
import slanglsp.analysis.DocumentSymbolReply
import slanglsp.language.SlangLanguage

@Service(Service.Level.PROJECT)
internal class NativeDocumentSymbols(
    private val project: Project,
    private val scope: CoroutineScope,
) : Disposable {
    private val editors = FileEditorManager.getInstance(project)
    private val sources = project.service<LiveSourceRevisions>()
    private val slangPsi = PsiModificationTracker.getInstance(project).forLanguage(SlangLanguage.INSTANCE)
    private val indexing = DumbService.getInstance(project).modificationTracker
    private val slots = mutableMapOf<VirtualFile, Slot>()
    private var disposed = false

    init {
        val connection = project.messageBus.connect(this)
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                if (!source.isFileOpen(file)) {
                    synchronized(slots) { slots.remove(file) }?.close()
                }
            }
        })
    }

    fun request(file: VirtualFile, document: Document, stamp: Long): CompletableFuture<DocumentSymbolReply?> {
        val slot = synchronized(slots) {
            if (disposed || project.isDisposed || !editors.isFileOpen(file)) {
                return CompletableFuture.completedFuture(null)
            }
            slots.getOrPut(file, ::Slot)
        }
        val revision = Revision(
            document, stamp, sources.sourceRevision(), slangPsi.modificationCount, indexing.modificationCount,
        )
        return slot.share(revision) { requestSymbols(file) }
    }

    override fun dispose() {
        synchronized(slots) { disposed = true }
        clear()
    }

    // Requests waiting for the client can continue across initialization. Stopping retires that client's work.
    fun clear() {
        val obsolete = synchronized(slots) {
            slots.values.toList().also { slots.clear() }
        }
        obsolete.forEach(Slot::close)
    }

    private fun requestSymbols(file: VirtualFile): CompletableFuture<DocumentSymbolReply?> {
        return scope.future {
            withTimeoutOrNull(10.seconds) {
                val client = awaitClient(file) ?: return@withTimeoutOrNull null
                val params = DocumentSymbolParams(client.getDocumentIdentifier(file))
                val symbols = client.sendSourceAnalysis(params.textDocument) { it.textDocumentService.documentSymbol(params) }
                    ?: return@withTimeoutOrNull null

                // Slang analyses require hierarchical symbols, not SymbolInformation entries.
                DocumentSymbolReply(symbols.map { it.right ?: return@withTimeoutOrNull null })
            }
        }
    }

    private suspend fun awaitClient(file: VirtualFile): LspClient? {
        while (file.isValid && editors.isFileOpen(file)) {
            runningSlangClient(project)?.let { return it }
            delay(50.milliseconds)
        }

        return null
    }

    internal data class Revision(
        val document: Document,
        val documentStamp: Long,
        val sources: LiveSourceRevisions.SourceRevision,
        val slangPsi: Long,
        val indexing: Long,
    )

    /** Keep in-flight work shareable and let the JVM reclaim completed symbol trees and their facts. */
    internal class Slot {
        private var revision: Revision? = null
        private var pending: CompletableFuture<DocumentSymbolReply?>? = null
        private var completed: SoftReference<DocumentSymbolReply>? = null
        private var closed = false

        fun share(
            current: Revision,
            start: () -> CompletableFuture<DocumentSymbolReply?>,
        ): CompletableFuture<DocumentSymbolReply?> {
            val (request, obsolete) = synchronized(this) {
                if (closed) return CompletableFuture.completedFuture(null)

                if (current == revision) {
                    completed?.get()?.let { return CompletableFuture.completedFuture(it) }
                    pending?.let { request ->
                        if (!request.isDone) return consumer(request)
                        if (!request.isCompletedExceptionally) {
                            request.getNow(null)?.let { return CompletableFuture.completedFuture(it) }
                        }
                    }
                }

                val previous = pending
                val next = start()
                revision = current
                pending = next
                completed = null
                next.whenComplete { reply, _ ->
                    synchronized(this) {
                        if (pending === next) {
                            pending = null
                            completed = reply?.let(::SoftReference)
                        }
                    }
                }
                next to previous
            }
            obsolete?.cancel(true)
            return consumer(request)
        }

        // Each consumer can stop waiting independently; a retired producer has no reply for its consumers.
        private fun consumer(request: CompletableFuture<DocumentSymbolReply?>): CompletableFuture<DocumentSymbolReply?> =
            request.exceptionally { failure -> if (request.isCancelled) null else throw failure }

        fun close() {
            val obsolete = synchronized(this) {
                closed = true
                revision = null
                completed = null
                pending.also { pending = null }
            }
            obsolete?.cancel(true)
        }
    }
}

internal fun runningSlangClient(project: Project): LspClient? {
    if (project.isDefault || project.isDisposed) {
        return null
    }

    return LspClientManager.getInstance(project).getClients<SlangLspProvider>()
        .firstOrNull { it.state == LspServerState.Running }
}
