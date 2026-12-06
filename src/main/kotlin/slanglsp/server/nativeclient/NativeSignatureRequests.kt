package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspServerState
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageServer

@Service(Service.Level.PROJECT)
internal class NativeSignatureRequests(private val project: Project) : Disposable {
    private val editors = FileEditorManager.getInstance(project)
    private var disposed = false
    private var replies: Replies? = null

    init {
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    synchronized(this@NativeSignatureRequests) {
                        if (replies?.file == file && !source.isFileOpen(file)) {
                            replies = null
                        }
                    }
                }
            },
        )
    }

    fun inEditor(file: VirtualFile, document: Document, offset: Int, timeoutMillis: Int): SignatureHelp? {
        val client = runningSlangClient(project) ?: return null
        if (!file.isValid || offset !in 0..document.textLength) {
            return null
        }
        val revisions = project.service<LiveSourceRevisions>()
        val revision = revisions.capture(file, document, client)
        synchronized(this) {
            replies?.takeIf { it.revision == revision }?.byOffset?.get(offset)?.let { return it }
        }
        val help = requestLiveDocumentSync(client, file, document, offset, timeoutMillis, ::send) ?: return null
        synchronized(this) {
            if (!disposed && !project.isDisposed && file.isValid && editors.isFileOpen(file) &&
                client.state == LspServerState.Running && revision == revisions.capture(file, document, client)) {
                val current = replies?.takeIf { it.revision == revision } ?: Replies(file, revision).also { replies = it }
                current.byOffset[offset] = help
                if (current.byOffset.size > MAX_SIGNATURE_REPLIES) {
                    current.byOffset.pollFirstEntry()
                }
            }
        }
        return help
    }

    @Synchronized
    fun clear() {
        replies = null
    }

    @Synchronized
    override fun dispose() {
        disposed = true
        replies = null
    }

    private fun send(server: LanguageServer, document: TextDocumentIdentifier, position: Position) =
        server.textDocumentService.signatureHelp(SignatureHelpParams(document, position))

    private class Replies(val file: VirtualFile, val revision: LiveSourceRevisions.Revision) {
        val byOffset = LinkedHashMap<Int, SignatureHelp>(MAX_SIGNATURE_REPLIES, 0.75f, true)
    }
}

private const val MAX_SIGNATURE_REPLIES = 8
