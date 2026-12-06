package slanglsp.server.nativeclient

import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.util.getLsp4jPosition
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/** A full-file request for transient hints; failures and canceled activations can be retried. */
@Service(Service.Level.PROJECT)
internal class NativeInlayRequests(private val project: Project) {
    /** Capture under read access before checking for prepared hints. */
    fun capture(file: VirtualFile, document: Document): LiveSourceRevisions.Revision? {
        val client = runningSlangClient(project) ?: return null
        if (!file.isValid || !client.descriptor.isSupportedFile(file)) {
            return null
        }
        return project.service<LiveSourceRevisions>().capture(file, document, client)
    }

    suspend fun inEditor(file: VirtualFile, revision: LiveSourceRevisions.Revision): List<InlayHint>? {
        val client = revision.client
        val params = readAction {
            val document = revision.document
            if (revision != capture(file, document)) {
                return@readAction null
            }
            val end = getLsp4jPosition(document, document.textLength)
            InlayHintParams(client.getDocumentIdentifier(file), Range(Position(0, 0), end))
        } ?: return null

        return try {
            withTimeoutOrNull(1500.milliseconds) {
                client.sendRequest { it.textDocumentService.inlayHint(params) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LOG.debug("On-demand Slang inlay hints unavailable", failure)
            null
        }
    }

    private companion object {
        val LOG = Logger.getInstance(NativeInlayRequests::class.java)
    }
}
