package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageServer

/** Stock slangd can publish an empty list for an unchanged file when its workspace is rebuilt. */
@Service(Service.Level.PROJECT)
internal class DiagnosticNotifications(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val editors = FileEditorManager.getInstance(project)
    private val revisions = project.service<LiveSourceRevisions>()
    private val gate = project.service<BackgroundLspRequests>()
    private val reported = mutableMapOf<Key, Report>()

    init {
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                if (!source.isFileOpen(file)) {
                    // A pending clear still needs to reach the native cache if the editor closes.
                    discard { _, report -> report.file == file && report.confirmation == null }
                }
            }
        })
    }

    fun wrap(descriptor: LspClientDescriptor, downstream: LspServerNotificationsHandler): LspServerNotificationsHandler =
        object : LspServerNotificationsHandler by downstream {
            override fun publishDiagnostics(params: PublishDiagnosticsParams) {
                receive(descriptor, downstream, params)
            }
        }

    fun stopped(descriptor: LspClientDescriptor) {
        discard { key, _ -> key.descriptor === descriptor }
    }

    override fun dispose() {
        discard { _, _ -> true }
    }

    // A successful request sent after the empty report can reload the file into slangd's workspace.
    fun coveringRequest(client: LspClient, uri: String): ((Boolean) -> Unit)? {
        val key = Key(client.descriptor, uri)
        synchronized(reported) {
            val report = reported[key] ?: return null
            if (report.confirmation == null || report.document.modificationStamp != report.stamp) return null

            val revision = revisions.sourceRevision()
            val coverage = report.coverage?.takeIf { it.revision == revision }
                ?: Coverage(revision).also { report.coverage = it }
            coverage.pending++
            return { success ->
                synchronized(reported) {
                    if (success) coverage.completed.complete(TimeSource.Monotonic.markNow())
                    coverage.pending--
                    if (coverage.pending == 0 && !coverage.completed.isCompleted) {
                        if (report.coverage === coverage) report.coverage = null
                        coverage.completed.complete(null)
                    }
                }
            }
        }
    }

    private fun receive(
        descriptor: LspClientDescriptor,
        downstream: LspServerNotificationsHandler,
        params: PublishDiagnosticsParams,
    ) {
        val key = Key(descriptor, params.uri)
        val client = if (params.version == null && params.uri.startsWith("file:")) {
            runningSlangClient(project)?.takeIf { it.descriptor === descriptor }
        } else {
            null
        }
        val next = if (client != null && params.diagnostics.isNotEmpty()) {
            val file = descriptor.findFileByUri(params.uri)?.takeIf(editors::isFileOpen)
            val document = file?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
            if (file != null && document != null) {
                Report(file, document, document.modificationStamp)
            } else {
                null
            }
        } else {
            null
        }

        synchronized(reported) {
            val previous = reported[key]
            if (client != null && params.diagnostics.isEmpty() && previous != null &&
                previous.document.modificationStamp == previous.stamp && editors.isFileOpen(previous.file) &&
                FileDocumentManager.getInstance().getCachedDocument(previous.file) === previous.document
            ) {
                if (previous.confirmation == null) {
                    previous.confirmation = scope.launch { confirmClear(client, key, previous, downstream, params) }
                }
                return
            }

            previous?.confirmation?.cancel()
            reported.remove(key)
            if (next != null && editors.isFileOpen(next.file)) {
                reported[key] = next
            }
            downstream.publishDiagnostics(params)
        }
    }

    private suspend fun confirmClear(
        client: LspClient,
        key: Key,
        previous: Report,
        downstream: LspServerNotificationsHandler,
        params: PublishDiagnosticsParams,
    ) {
        try {
            do {
                val revision = revisions.sourceRevision()
                // Let the semantic worker or a foreground request cover this file first.
                delay(ANALYSIS_GRACE)
                if (previous.document.modificationStamp != previous.stamp || !editors.isFileOpen(previous.file)) break
                if (revisions.sourceRevision() != revision) continue

                val covered = coverage(previous, revision)?.let {
                    withTimeoutOrNull(REQUEST_TIMEOUT) { it.completed.await() }
                }
                val checked = covered ?: gate.recheck {
                    if (!editors.isFileOpen(previous.file) || previous.document.modificationStamp != previous.stamp ||
                        revisions.sourceRevision() != revision
                    ) return@recheck null

                    val completed = coverage(previous, revision)?.completed
                    if (completed?.isCompleted == true) {
                        completed.await()?.let { return@recheck it }
                    }
                    // A fresh document-symbol request loads this file into slangd's current workspace.
                    withTimeoutOrNull(REQUEST_TIMEOUT) {
                        val request = DocumentSymbolParams(client.getDocumentIdentifier(previous.file))
                        client.sendRequest { it.textDocumentService.documentSymbol(request) }
                            ?.let { TimeSource.Monotonic.markNow() }
                    }
                }
                if (checked == null && revisions.sourceRevision() == revision) break
                // Allow one stock slangd publish interval. A clean file produces no second empty list.
                if (checked != null) delay(PUBLISH_INTERVAL - checked.elapsedNow())
            } while (revisions.sourceRevision() != revision && editors.isFileOpen(previous.file) &&
                previous.document.modificationStamp == previous.stamp
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LOG.debug("Could not recheck Slang diagnostics", failure)
        } finally {
            if (currentCoroutineContext().isActive) {
                synchronized(reported) {
                    if (reported[key] === previous) {
                        reported.remove(key)
                        downstream.publishDiagnostics(params)
                    }
                }
            }
        }
    }

    private fun coverage(report: Report, revision: LiveSourceRevisions.SourceRevision): Coverage? =
        synchronized(reported) { report.coverage?.takeIf { it.revision == revision } }

    private fun discard(matches: (Key, Report) -> Boolean) {
        synchronized(reported) {
            reported.entries.removeIf { (key, report) ->
                if (!matches(key, report)) return@removeIf false

                report.confirmation?.cancel()
                true
            }
        }
    }

    private data class Key(val descriptor: LspClientDescriptor, val uri: String)

    private class Report(val file: VirtualFile, val document: Document, val stamp: Long) {
        var confirmation: Job? = null
        var coverage: Coverage? = null
    }

    private class Coverage(val revision: LiveSourceRevisions.SourceRevision) {
        val completed = CompletableDeferred<TimeMark?>()
        var pending = 0
    }

    private companion object {
        val LOG = Logger.getInstance(DiagnosticNotifications::class.java)
    }
}

private val ANALYSIS_GRACE = 300.milliseconds
private val REQUEST_TIMEOUT = 1.seconds
private val PUBLISH_INTERVAL = 1_250.milliseconds

/** Only count an actual reply from the live server, including a legitimate null hover response. */
internal suspend fun <T> LspClient.sendSourceAnalysis(
    identifier: TextDocumentIdentifier,
    send: (LanguageServer) -> CompletableFuture<T>,
): T? = sendRequest { server ->
    val completed = project.getServiceIfCreated(DiagnosticNotifications::class.java)
        ?.coveringRequest(this, identifier.uri)
    try {
        val request = send(server)
        if (completed != null) request.whenComplete { _, failure -> completed(failure == null) }
        request
    } catch (failure: Exception) {
        completed?.invoke(false)
        throw failure
    }
}
