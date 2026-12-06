package slanglsp.server.nativeclient

import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await

/** Send one window at a time and deliver its replies in request order. */
internal suspend fun <T, R> List<T>.forEachVerificationReply(
    windowSize: Int,
    send: (T) -> CompletableFuture<R>,
    consume: (T, R) -> Unit,
) {
    for (window in asSequence().chunked(windowSize)) {
        val replies = coroutineScope {
            window.map { item ->
                async(start = CoroutineStart.UNDISPATCHED) { send(item).await() }
            }.awaitAll()
        }
        for ((index, reply) in replies.withIndex()) {
            consume(window[index], reply)
        }
    }
}
