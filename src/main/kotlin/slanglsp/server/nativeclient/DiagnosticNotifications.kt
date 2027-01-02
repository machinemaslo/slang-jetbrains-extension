package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.readActionBlocking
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageServer
import slanglsp.build.ShaderDiagnostic

private val diagnosticWhitespace = Regex("""\s+""")

/** Codes alone identify an error class, not the offending operands. */
internal fun Diagnostic.matches(issue: ShaderDiagnostic): Boolean {
    if (range.start.line != issue.line - 1 || range.start.character != issue.column - 1) return false
    if (severity != null && severity != (if (issue.error) DiagnosticSeverity.Error else DiagnosticSeverity.Warning)) return false
    val nativeCode = code?.let { it.left ?: it.right?.toString() }
    val compilerCode = issue.code
    if (nativeCode != null && compilerCode != null && nativeCode.removePrefix("E").trimStart('0') !=
        compilerCode.removePrefix("E").trimStart('0')
    ) return false
    val text = message.trim()
    val expected = issue.message.trim()
    if (text == expected) return true
    if (nativeCode == null || compilerCode == null) return false
    val normalized = text.removePrefix("[$nativeCode]").removePrefix("[$compilerCode]").trimStart()
    return normalized.replace(diagnosticWhitespace, " ") == expected.replace(diagnosticWhitespace, " ")
}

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
                    discard { _, report ->
                        if (report.file != file) return@discard false
                        report.recheckReady?.trySend(Unit)
                        report.confirmation == null
                    }
                }
            }
        })
    }

    fun wrap(descriptor: LspClientDescriptor, downstream: LspServerNotificationsHandler): LspServerNotificationsHandler =
        object : LspServerNotificationsHandler by downstream {
            override fun publishDiagnostics(params: PublishDiagnosticsParams) {
                receive(descriptor, downstream, params)
            }

            override fun refreshInlayHints(): CompletableFuture<Void> =
                refreshOpenedFiles(downstream::refreshInlayHints)

            override fun refreshSemanticTokens(): CompletableFuture<Void> =
                refreshOpenedFiles(downstream::refreshSemanticTokens)
        }

    // In 262 both handlers iterate the open-file set on the RPC thread. Editor opens and closes
    // mutate it under write actions. Run the side effects once and release read access before awaiting.
    private fun refreshOpenedFiles(refresh: () -> CompletableFuture<Void>): CompletableFuture<Void> =
        scope.future { readActionBlocking(refresh) }.thenCompose { it }

    fun stopped(descriptor: LspClientDescriptor) {
        discard { key, _ -> key.descriptor === descriptor }
    }

    fun reports(document: Document, issue: ShaderDiagnostic): Boolean = synchronized(reported) {
        reported.values.any { report ->
            report.document === document && report.stamp == document.modificationStamp &&
                report.diagnostics.any { it.matches(issue) }
        }
    }

    fun obsolete(file: VirtualFile, diagnostic: Diagnostic): Boolean = synchronized(reported) {
        reported.values.any { report ->
            report.file == file && report.stamp != report.document.modificationStamp && diagnostic in report.diagnostics
        }
    }

    override fun dispose() {
        discard { _, _ -> true }
    }

    // A successful request sent after the empty report can reload the file into slangd's workspace.
    fun coveringRequest(client: LspClient, uri: String): ((Boolean) -> Unit)? {
        val key = Key(client.descriptor, uri)
        synchronized(reported) {
            val report = reported[key] ?: return null
            if (report.confirmation == null || !isCurrentBuffer(report)) return null

            val revision = revisions.workspaceRevision()
            val stamp = report.document.modificationStamp
            val coverage = report.coverage?.takeIf { it.revision == revision && it.stamp == stamp }
                ?: Coverage(revision, stamp).also { report.coverage = it }
            coverage.pending++
            return { success ->
                synchronized(reported) {
                    if (success && coverage.completed.complete(TimeSource.Monotonic.markNow())) {
                        report.recheckReady?.trySend(Unit)
                    }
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
                Report(file, document, document.modificationStamp, revisions.editorRevision(), params.diagnostics.toList())
            } else {
                null
            }
        } else {
            null
        }

        synchronized(reported) {
            val previous = reported[key]
            if (client != null && params.diagnostics.isEmpty() && previous != null &&
                editors.isFileOpen(previous.file) && isCurrentBuffer(previous) &&
                (previous.document.modificationStamp == previous.stamp || previous.editorRevision != revisions.editorRevision())
            ) {
                // slangd can retain the same report across an edit and then clear it on a tab change.
                if (previous.confirmation == null) {
                    val ready = Channel<Unit>(Channel.CONFLATED)
                    previous.recheckReady = ready
                    previous.confirmation = scope.launch { confirmClear(client, key, previous, downstream, params, ready) }
                }
                return
            }

            previous?.confirmation?.cancel()
            reported.remove(key)
            if (next != null && editors.isFileOpen(next.file)) {
                reported[key] = next
                if (previous != null && previous.document === next.document &&
                    previous.stamp == next.stamp && previous.diagnostics == next.diagnostics
                ) {
                    // A workspace rebuild can reproduce the exact report IntelliJ already paints.
                    return
                }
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
        ready: Channel<Unit>,
    ) {
        try {
            var failures = 0
            while (isCurrentBuffer(previous) && editors.isFileOpen(previous.file)) {
                val stamp = previous.document.modificationStamp
                val revision = revisions.workspaceRevision()
                // Let the semantic worker or a foreground request cover this file first.
                delay(ANALYSIS_GRACE)
                if (!isCurrentBuffer(previous) || !editors.isFileOpen(previous.file)) break
                if (previous.document.modificationStamp != stamp || revisions.workspaceRevision() != revision) continue

                val covered = coverage(previous, revision, stamp)?.let {
                    withTimeoutOrNull(REQUEST_TIMEOUT) { it.completed.await() }
                }
                val checked = covered ?: try {
                    gate.recheck {
                        if (!editors.isFileOpen(previous.file) || !isCurrentBuffer(previous) ||
                            previous.document.modificationStamp != stamp || revisions.workspaceRevision() != revision
                        ) return@recheck null

                        val completed = coverage(previous, revision, stamp)?.completed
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
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    LOG.debug("Could not recheck Slang diagnostics", failure)
                    null
                }
                if (checked == null) {
                    if (!isCurrentBuffer(previous) || !editors.isFileOpen(previous.file)) break
                    if (previous.document.modificationStamp != stamp || revisions.workspaceRevision() != revision) continue
                    // Stop sending retries to a slow server. A later successful editor request can confirm the clear.
                    if (++failures >= 2) ready.receive()
                    continue
                }
                failures = 0
                // Allow one stock slangd publish interval. A clean file produces no second empty list.
                delay(PUBLISH_INTERVAL - checked.elapsedNow())
                synchronized(reported) {
                    if (reported[key] !== previous || !isCurrentBuffer(previous)) return
                    if (previous.document.modificationStamp == stamp && revisions.workspaceRevision() == revision) {
                        reported.remove(key)
                        downstream.publishDiagnostics(params)
                        return
                    }
                }
            }
        } finally {
            if (currentCoroutineContext().isActive) {
                synchronized(reported) {
                    if (reported[key] === previous) {
                        val open = editors.isFileOpen(previous.file)
                        previous.confirmation = null
                        previous.coverage = null
                        previous.recheckReady = null
                        if (!open || !isCurrentBuffer(previous)) {
                            reported.remove(key)
                            if (!open && isCurrentBuffer(previous) && previous.document.modificationStamp == previous.stamp) {
                                downstream.publishDiagnostics(params)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isCurrentBuffer(report: Report): Boolean =
        report.file.isValid &&
            FileDocumentManager.getInstance().getCachedDocument(report.file) === report.document

    private fun coverage(report: Report, revision: LiveSourceRevisions.WorkspaceRevision, stamp: Long): Coverage? =
        synchronized(reported) { report.coverage?.takeIf { it.revision == revision && it.stamp == stamp } }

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

    private class Report(
        val file: VirtualFile,
        val document: Document,
        val stamp: Long,
        val editorRevision: Long,
        val diagnostics: List<Diagnostic>,
    ) {
        var confirmation: Job? = null
        var coverage: Coverage? = null
        var recheckReady: Channel<Unit>? = null
    }

    private class Coverage(val revision: LiveSourceRevisions.WorkspaceRevision, val stamp: Long) {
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
