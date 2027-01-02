package slanglsp.server.nativeclient

import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.util.getLsp4jPosition
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageServer
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.DocumentSymbolReply
import slanglsp.server.protocol.definitionLocations
import slanglsp.server.protocol.protocolLocation

/** Live editor requests and snapshot verification for files that may not have an open editor. */
@Service(Service.Level.PROJECT)
internal class NativeNavigationRequests(private val project: Project, private val scope: CoroutineScope) {
    fun definitions(
        file: VirtualFile,
        document: Document,
        offset: Int,
        verify: Boolean,
        includePaths: Set<Path>? = null,
    ): CompletableFuture<List<Location>?> {
        if (!verify && includePaths == null) {
            return request(file, document, offset, send = ::sendDefinitionRequest, convert = ::definitionLocations)
        }
        val stamp = document.modificationStamp
        return scope.future {
            project.service<NativeVerification>().withSnapshot(file, document, stamp, includePaths.orEmpty()) { snapshot ->
                val position = readAction {
                    if (!file.isValid || document.modificationStamp != stamp || offset !in 0..document.textLength) {
                        return@readAction null
                    }
                    getLsp4jPosition(document, offset)
                } ?: return@withSnapshot null
                snapshot.cachedDefinition(offset)?.let { return@withSnapshot it }
                val targets = snapshot.send { server, identifier ->
                    definitionLocations(sendDefinitionRequest(server, identifier, position).await())
                } ?: return@withSnapshot null
                snapshot.rememberDefinition(offset, targets)
                targets
            }
        }
    }

    class DefinitionBatch(
        val replies: List<CompletableFuture<List<Location>?>>,
        private val request: CompletableFuture<*>,
    ) : AutoCloseable {
        override fun close() {
            if (!request.isDone) {
                request.cancel(true)
            }
        }
    }

    fun verificationDefinitions(
        file: VirtualFile,
        document: Document,
        stamp: Long,
        offsets: List<Int>,
        reuseSuccessfulReplies: Boolean = false,
    ): DefinitionBatch {
        val replies = List(offsets.size) { CompletableFuture<List<Location>?>() }
        val request = scope.future {
            project.service<NativeVerification>().withSnapshot(file, document, stamp) { snapshot ->
                val missing = if (reuseSuccessfulReplies) {
                    offsets.indices.filter { index ->
                        val cached = snapshot.cachedDefinition(offsets[index])
                        if (cached != null) {
                            replies[index].complete(cached)
                        }
                        cached == null
                    }
                } else {
                    offsets.indices
                }
                if (missing.none()) {
                    return@withSnapshot Unit
                }

                val positions = readAction {
                    if (!file.isValid || document.modificationStamp != stamp) {
                        return@readAction null
                    }
                    missing.map { index ->
                        val offset = offsets[index]
                        index to offset.takeIf { it in 0..document.textLength }?.let { getLsp4jPosition(document, it) }
                    }
                } ?: return@withSnapshot null

                // Send the missing requests after one synchronization, preserving each reply's position in the window.
                snapshot.send { server, identifier ->
                    coroutineScope {
                        for ((index, position) in positions) {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    ensureActive()
                                    val response = position?.let { sendDefinitionRequest(server, identifier, it).await() }
                                    val targets = definitionLocations(response)
                                    if (reuseSuccessfulReplies && targets != null) {
                                        snapshot.rememberDefinition(offsets[index], targets)
                                    }
                                    replies[index].complete(targets)
                                } catch (cancelled: CancellationException) {
                                    replies[index].completeExceptionally(cancelled)
                                    throw cancelled
                                } catch (failure: Exception) {
                                    replies[index].completeExceptionally(failure)
                                }
                            }
                        }
                    }
                }
            }
        }
        request.whenComplete { _, failure ->
            for (reply in replies) {
                if (failure == null) {
                    reply.complete(null)
                } else {
                    reply.completeExceptionally(failure)
                }
            }
        }
        return DefinitionBatch(replies, request)
    }

    fun definitionsInEditor(file: VirtualFile, document: Document, offset: Int, timeoutMillis: Int): List<Location>? =
        definitionLocations(requestLiveDocumentSync(project, file, document, offset, timeoutMillis, ::sendDefinitionRequest))

    fun definitionsInSnapshot(
        file: VirtualFile,
        document: Document,
        offset: Int,
        timeoutMillis: Int,
    ): List<Location>? {
        val request = definitions(file, document, offset, verify = true)
        return try {
            // The verification server has its own startup deadline. Bound the total wait as well.
            AnalysisDeadline.open(timeoutMillis.milliseconds).use { AnalysisDeadline.awaitOwned(request) }
        } catch (failure: CompletionException) {
            log.debug("Snapshot definition unavailable", failure)
            null
        }
    }

    private fun sendDefinitionRequest(server: LanguageServer, identifier: TextDocumentIdentifier, position: Position) =
        server.textDocumentService.definition(DefinitionParams(identifier, position))

    fun references(file: VirtualFile, document: Document, offset: Int): CompletableFuture<List<Location>?> {
        return request(file, document, offset, supported = { client ->
            val capability = client.initializeResult?.capabilities?.referencesProvider
            // Older slangd versions only support definition requests. Keep the indexed fallback.
            capability != null && (capability.isRight || capability.left == true)
        }, send = { server, identifier, position ->
            val params = ReferenceParams(identifier, position, ReferenceContext(false))
            server.textDocumentService.references(params)
        }) { response ->
            response?.mapNotNull { protocolLocation(it.uri, it.range) }
        }
    }

    fun hover(
        file: VirtualFile,
        document: Document,
        offset: Int,
        verify: Boolean = false,
        includePaths: Set<Path>? = null,
    ): CompletableFuture<MarkupContent?> {
        return request(file, document, offset, verify, includePaths, coversDiagnostics = true, send = { server, identifier, position ->
            server.textDocumentService.hover(HoverParams(identifier, position))
        }) { response -> response?.contents?.right }
    }

    fun snapshotSignatureHelp(
        file: VirtualFile,
        document: Document,
        offset: Int,
        includePaths: Set<Path>,
    ): CompletableFuture<SignatureHelp?> =
        request(file, document, offset, includePaths = includePaths, send = { server, identifier, position ->
            server.textDocumentService.signatureHelp(SignatureHelpParams(identifier, position))
        }, convert = { it })

    class HoverCache<T : Any>(val convert: (String) -> T?) {
        private data class Entry<T>(val revision: Any, val values: MutableMap<Int, T>)

        private val entries = mutableMapOf<VirtualFile, Entry<T>>()

        // Accessed only under the verification mutex, once the request snapshot is known.
        fun values(file: VirtualFile, revision: Any): MutableMap<Int, T> {
            val previous = entries[file]
            if (previous?.revision == revision) {
                return previous.values
            }
            val values = mutableMapOf<Int, T>()
            entries[file] = Entry(revision, values)
            return values
        }
    }

    fun <T : Any> verificationHovers(
        file: VirtualFile,
        document: Document,
        stamp: Long,
        offsets: List<Int>,
        cache: HoverCache<T>,
    ): CompletableFuture<List<T?>?> = scope.future {
        project.service<NativeVerification>().withSnapshot(file, document, stamp) { snapshot ->
            val values = cache.values(file, snapshot.revision)
            val missing = offsets.filterNot(values::containsKey).distinct()

            if (missing.isNotEmpty()) {
                val positions = readAction {
                    if (!file.isValid || document.modificationStamp != stamp ||
                        missing.any { it !in 0..document.textLength }) {
                        return@readAction null
                    }
                    missing.associateWith { getLsp4jPosition(document, it) }
                } ?: return@withSnapshot null

                snapshot.send { server, identifier ->
                    missing.forEachVerificationReply(HOVER_WINDOW, send = { offset ->
                        server.textDocumentService.hover(HoverParams(identifier, positions.getValue(offset)))
                    }) { offset, reply ->
                        reply?.contents?.right?.value?.let(cache.convert)?.let { values[offset] = it }
                    }
                } ?: return@withSnapshot null
            }
            offsets.map(values::get)
        }
    }

    fun verificationSymbols(file: VirtualFile, document: Document, stamp: Long): CompletableFuture<DocumentSymbolReply?> {
        return scope.future {
            project.service<NativeVerification>().withSnapshot(file, document, stamp) { snapshot ->
                snapshot.documentSymbols()?.takeIf { it.allHierarchical }
            }
        }
    }

    private fun <Wire, T> request(
        file: VirtualFile,
        document: Document,
        offset: Int,
        verify: Boolean = false,
        includePaths: Set<Path>? = null,
        supported: (LspClient) -> Boolean = { true },
        coversDiagnostics: Boolean = false,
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

            if (verify || includePaths != null) {
                val verification = project.service<NativeVerification>()
                return@future verification.request(file, document, stamp, includePaths.orEmpty()) { server, identifier ->
                    convert(send(server, identifier, position).await())
                }
            }

            val client = runningSlangClient(project) ?: return@future null
            if (!client.descriptor.isSupportedFile(file) || !supported(client)) {
                return@future null
            }

            val identifier = client.getDocumentIdentifier(file)
            val response = if (coversDiagnostics) {
                client.sendSourceAnalysis(identifier) { send(it, identifier, position) }
            } else {
                client.sendRequest { send(it, identifier, position) }
            }
            convert(response)
        }
    }

    private companion object {
        const val HOVER_WINDOW = 8
        val log = Logger.getInstance(NativeNavigationRequests::class.java)
    }
}
