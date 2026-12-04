package slanglsp.server.nativeclient

import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.progress.checkCanceled
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.util.getLsp4jPosition
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageServer
import slanglsp.analysis.AnalysisDeadline

/** Live editor requests and snapshot verification for files that may not have an open editor. */
@Service(Service.Level.PROJECT)
internal class NativeNavigationRequests(private val project: Project, private val scope: CoroutineScope) {
    fun definitions(
        file: VirtualFile,
        document: Document,
        offset: Int,
        verify: Boolean,
    ): CompletableFuture<List<Location>?> =
        request(file, document, offset, verify, send = ::sendDefinitionRequest, convert = ::definitionLocations)

    fun definitionsInEditor(file: VirtualFile, document: Document, offset: Int, timeoutMillis: Int): List<Location>? =
        definitionLocations(requestLiveDocumentSync(project, file, document, offset, timeoutMillis, ::sendDefinitionRequest))

    fun definitionsInSnapshot(
        file: VirtualFile,
        document: Document,
        offset: Int,
        responseTimeoutMillis: Int,
    ): List<Location>? {
        val request = request(
            file, document, offset, verify = true, snapshotResponseTimeout = responseTimeoutMillis.milliseconds,
            send = ::sendDefinitionRequest, convert = ::definitionLocations,
        )
        return try {
            // The verification server has its own startup deadline. Bound the total wait as well.
            AnalysisDeadline.open().use { AnalysisDeadline.await(request) }
        } catch (failure: CompletionException) {
            log.debug("Snapshot definition unavailable", failure)
            null
        } finally {
            if (!request.isDone) {
                request.cancel(true)
            }
        }
    }

    private fun sendDefinitionRequest(server: LanguageServer, identifier: TextDocumentIdentifier, position: Position) =
        server.textDocumentService.definition(DefinitionParams(identifier, position))

    private fun definitionLocations(response: Either<out List<Location>, out List<LocationLink>>?): List<Location>? =
        when {
            response == null -> null
            response.isLeft -> response.left.mapNotNull { location(it.uri, it.range) }
            else -> response.right.mapNotNull { location(it.targetUri, it.targetSelectionRange) }
        }

    fun references(file: VirtualFile, document: Document, offset: Int): CompletableFuture<List<Location>?> {
        return request(file, document, offset, supported = { client ->
            val capability = client.initializeResult?.capabilities?.referencesProvider
            // Older slangd versions only support definition requests. Keep the indexed fallback.
            capability != null && (capability.isRight || capability.left == true)
        }, send = { server, identifier, position ->
            val params = ReferenceParams(identifier, position, ReferenceContext(false))
            server.textDocumentService.references(params)
        }) { response ->
            response?.mapNotNull { location(it.uri, it.range) }
        }
    }

    fun semanticToken(file: VirtualFile, document: Document, offset: Int): CompletableFuture<String?> {
        val stamp = document.modificationStamp
        return scope.future {
            val client = runningSlangClient(project) ?: return@future null
            val provider = client.initializeResult?.capabilities?.semanticTokensProvider ?: return@future null
            if (provider.full?.let { it.isRight || it.left == true } != true ||
                !client.descriptor.isSupportedFile(file)) return@future null
            val position = readAction {
                if (!file.isValid || stamp != document.modificationStamp || offset !in 0 until document.textLength) {
                    return@readAction null
                }
                getLsp4jPosition(document, offset)
            } ?: return@future null

            val params = SemanticTokensParams(client.getDocumentIdentifier(file))
            val data = client.sendRequest { it.textDocumentService.semanticTokensFull(params) }?.data ?: return@future null
            if (document.modificationStamp != stamp) return@future null
            tokenAt(position, data, provider.legend?.tokenTypes.orEmpty())
        }
    }

    private suspend fun tokenAt(position: Position, data: List<Int>, types: List<String>): String? {
        if (data.size % 5 != 0) return null
        var line = 0
        var column = 0
        for (index in data.indices step 5) {
            checkCanceled()
            val lineDelta = data[index]
            line += lineDelta
            column = if (lineDelta == 0) column + data[index + 1] else data[index + 1]
            if (line > position.line || (line == position.line && column > position.character)) return null
            if (line == position.line && position.character - column < data[index + 2]) {
                return types.getOrNull(data[index + 3])
            }
        }
        return null
    }

    fun hover(
        file: VirtualFile,
        document: Document,
        offset: Int,
        verify: Boolean = false,
    ): CompletableFuture<MarkupContent?> {
        return request(file, document, offset, verify, send = { server, identifier, position ->
            server.textDocumentService.hover(HoverParams(identifier, position))
        }) { response -> response?.contents?.right }
    }

    fun verificationSymbols(file: VirtualFile, document: Document, stamp: Long): CompletableFuture<List<DocumentSymbol>?> {
        return scope.future {
            project.service<NativeVerification>().request(file, document, stamp) { server, identifier ->
                val symbols = server.textDocumentService.documentSymbol(DocumentSymbolParams(identifier)).await()
                    ?: return@request null

                symbols.map { it.right ?: return@request null }
            }
        }
    }

    private fun <Wire, T> request(
        file: VirtualFile,
        document: Document,
        offset: Int,
        verify: Boolean = false,
        supported: (LspClient) -> Boolean = { true },
        snapshotResponseTimeout: Duration? = null,
        send: (LanguageServer, TextDocumentIdentifier, Position) -> CompletableFuture<Wire>,
        convert: (Wire?) -> T?,
    ): CompletableFuture<T?> {
        val stamp = document.modificationStamp
        return scope.future {
            val position = readAction {
                if (!file.isValid || stamp != document.modificationStamp || offset !in 0..document.textLength) {
                    return@readAction null
                }

                getLsp4jPosition(document, offset)
            } ?: return@future null

            if (verify) {
                return@future project.service<NativeVerification>().request(file, document, stamp) { server, identifier ->
                    val response = if (snapshotResponseTimeout == null) {
                        send(server, identifier, position).await()
                    } else {
                        withTimeoutOrNull(snapshotResponseTimeout) { send(server, identifier, position).await() }
                    }
                    convert(response)
                }
            }

            val client = runningSlangClient(project) ?: return@future null
            if (!client.descriptor.isSupportedFile(file) || !supported(client)) {
                return@future null
            }

            val identifier = client.getDocumentIdentifier(file)
            convert(client.sendRequest { send(it, identifier, position) })
        }
    }

    private fun location(uri: String?, range: Range?): Location? {
        val start = range?.start ?: return null
        val end = range.end ?: return null

        return uri?.let { Location(it, Range(start, end)) }
    }

    private companion object {
        val log = Logger.getInstance(NativeNavigationRequests::class.java)
    }
}
