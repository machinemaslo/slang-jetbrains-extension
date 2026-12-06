package slanglsp.server.nativeclient

import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.util.getLsp4jPosition
import java.util.concurrent.CompletableFuture
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageServer

/** For IDE extensions with synchronous callbacks. Does not open a document or start a client. */
internal fun <T> requestLiveDocumentSync(
    project: Project,
    file: VirtualFile,
    document: Document,
    offset: Int,
    timeoutMillis: Int,
    send: (LanguageServer, TextDocumentIdentifier, Position) -> CompletableFuture<T>,
): T? {
    val client = runningSlangClient(project) ?: return null
    return requestLiveDocumentSync(client, file, document, offset, timeoutMillis, send)
}

internal fun <T> requestLiveDocumentSync(
    client: LspClient,
    file: VirtualFile,
    document: Document,
    offset: Int,
    timeoutMillis: Int,
    send: (LanguageServer, TextDocumentIdentifier, Position) -> CompletableFuture<T>,
): T? {
    val stamp = document.modificationStamp
    if (!file.isValid || offset !in 0..document.textLength || !client.descriptor.isSupportedFile(file)) {
        return null
    }
    val identifier = client.getDocumentIdentifier(file)
    val position = getLsp4jPosition(document, offset)
    val response = client.sendRequestSync(timeoutMillis) { send(it, identifier, position) }
    return response.takeIf { document.modificationStamp == stamp }
}
