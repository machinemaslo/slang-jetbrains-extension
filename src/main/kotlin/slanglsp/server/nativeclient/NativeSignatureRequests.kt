package slanglsp.server.nativeclient

import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageServer

@Service(Service.Level.PROJECT)
internal class NativeSignatureRequests(private val project: Project) {
    fun inEditor(file: VirtualFile, document: Document, offset: Int, timeoutMillis: Int): SignatureHelp? =
        requestLiveDocumentSync(project, file, document, offset, timeoutMillis, ::send)

    private fun send(server: LanguageServer, document: TextDocumentIdentifier, position: Position) =
        server.textDocumentService.signatureHelp(SignatureHelpParams(document, position))
}
