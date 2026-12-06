package slanglsp.analysis

import com.intellij.openapi.editor.impl.DocumentImpl
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.server.nativeclient.LiveSourceRevisions
import slanglsp.server.nativeclient.NativeDocumentSymbols

internal class DocumentSymbolRequestsTest {
    @Test
    fun sharesRequestsAndInvalidatesOnDocumentProjectOrServerChanges() {
        val slot = NativeDocumentSymbols.Slot()
        val document = DocumentImpl("")
        val revision = revision(document)
        val wire = CompletableFuture<DocumentSymbolReply?>()
        val reply = DocumentSymbolReply(emptyList())
        val count = AtomicInteger()
        val first =
            slot.share(revision) {
                count.incrementAndGet()
                wire
            }
        val second = slot.share(revision) { error("Should share the in-flight request") }
        first.cancel(true)
        Assertions.assertFalse(wire.isCancelled)
        wire.complete(reply)
        Assertions.assertSame(reply, second.join())
        Assertions.assertSame(
            reply,
            slot
                .share(revision) {
                    error("Should reuse the completed request")
                }
                .join())

        for (next in
            listOf(
                revision.copy(documentStamp = 2),
                revision.copy(documentStamp = 2, slangPsi = 3),
                revision.copy(documentStamp = 2, slangPsi = 3, sources = revision.sources.copy(server = 4)))) {
            slot
                .share(next) {
                    count.incrementAndGet()
                    CompletableFuture.completedFuture(reply)
                }
                .join()
        }
        Assertions.assertEquals(4, count.get())
    }

    @Test
    fun retriesFailedAndUnavailableRequests() {
        val slot = NativeDocumentSymbols.Slot()
        val revision = revision()
        Assertions.assertTrue(
            slot
                .share(revision) {
                    CompletableFuture.failedFuture(IllegalStateException())
                }
                .isCompletedExceptionally())
        Assertions.assertNull(
            slot
                .share(revision) {
                    CompletableFuture.completedFuture(null)
                }
                .join())
        val reply = DocumentSymbolReply(emptyList())
        Assertions.assertSame(
            reply,
            slot
                .share(revision) {
                    CompletableFuture.completedFuture(reply)
                }
                .join())
    }

    @Test
    fun supersedingARevisionCancelsItsProducerAndKeepsTheNewReply() {
        val slot = NativeDocumentSymbols.Slot()
        val old = revision()
        val current = old.copy(documentStamp = 2)
        val oldWire = CompletableFuture<DocumentSymbolReply?>()
        val currentReply = DocumentSymbolReply(emptyList())

        val previous = slot.share(old) { oldWire }
        slot.share(current) { CompletableFuture.completedFuture(currentReply) }
        Assertions.assertTrue(oldWire.isCancelled)
        Assertions.assertNull(previous.join())
        Assertions.assertFalse(oldWire.complete(DocumentSymbolReply(emptyList())))
        Assertions.assertSame(currentReply, slot.share(current) { error("Should reuse the current reply") }.join())
    }

    @Test
    fun closingTheSlotCancelsTheProducerAndRejectsLateRequests() {
        val slot = NativeDocumentSymbols.Slot()
        val revision = revision()
        val wire = CompletableFuture<DocumentSymbolReply?>()
        slot.share(revision) { wire }
        slot.close()

        Assertions.assertTrue(wire.isCancelled)
        Assertions.assertNull(slot.share(revision) { error("The closed slot must not start another request") }.join())
    }

    private fun revision(document: DocumentImpl = DocumentImpl("")) = NativeDocumentSymbols.Revision(
        document, 1, LiveSourceRevisions.SourceRevision(1, 1, 1, 3), 2, 1,
    )
}
