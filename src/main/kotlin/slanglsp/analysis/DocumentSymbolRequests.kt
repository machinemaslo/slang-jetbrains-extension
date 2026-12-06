package slanglsp.analysis

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.PsiFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import slanglsp.server.nativeclient.NativeDocumentSymbols
import slanglsp.server.nativeclient.NativeNavigationRequests

/** Shares live document symbols and delegates batch reuse to the verified snapshot. */
internal object DocumentSymbolRequests {
    private val VERIFIED_REQUEST_TIMEOUT = 10.seconds

    fun await(file: PsiFile, document: Document, stamp: Long, batch: Boolean): DocumentSymbolReply? =
        AnalysisDeadline.awaitOwned(get(file, document, stamp, batch))

    fun get(
        file: PsiFile,
        document: Document,
        stamp: Long,
        batch: Boolean,
    ): CompletableFuture<DocumentSymbolReply?> {
        return runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp) {
                throw ProcessCanceledException()
            }

            val project = file.project
            val virtualFile = file.virtualFile ?: return@runReadActionBlocking CompletableFuture.completedFuture(null)
            if (batch) {
                return@runReadActionBlocking boundRequest(
                    project.service<NativeNavigationRequests>().verificationSymbols(virtualFile, document, stamp),
                )
            }
            project.service<NativeDocumentSymbols>().request(virtualFile, document, stamp)
        }
    }

    private fun <T> boundRequest(source: CompletableFuture<T>): CompletableFuture<T> {
        val bounded = source.copy().orTimeout(VERIFIED_REQUEST_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        bounded.whenComplete { _, failure ->
            if (failure != null && !source.isDone) {
                source.cancel(true)
            }
        }
        return bounded
    }
}
