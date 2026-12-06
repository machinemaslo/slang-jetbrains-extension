package slanglsp.mcp

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

// Submit without a caller coroutine context so a shared download can outlive that request.
private val downloadExecutor = Dispatchers.IO.asExecutor()

/** Keeps a bounded set of documents and shares refreshes independently of any one caller. */
internal class DocumentationCache<K : Any, V : Any>(
    private val nanoTime: () -> Long,
    private val capacity: Int,
    private val lifetimeNanos: Long,
    private val staleRetryNanos: Long = 0,
) {
    private data class Entry<V>(val value: V, val storedAt: Long, val lifetime: Long)

    private val entries = LinkedHashMap<K, Entry<V>>(capacity, 0.75f, true)
    private val inFlight = HashMap<K, CompletableFuture<V>>()

    @Throws(IOException::class, InterruptedException::class)
    fun get(key: K, load: () -> V): V {
        if (Thread.interrupted()) throw InterruptedException()
        val pending = synchronized(entries) {
            val entry = entries[key]
            if (entry != null && nanoTime() - entry.storedAt < entry.lifetime) {
                return entry.value
            }
            inFlight[key] ?: CompletableFuture<V>().also { future ->
                inFlight[key] = future
                try {
                    downloadExecutor.execute { refresh(key, entry, future, load) }
                } catch (failure: Throwable) {
                    inFlight.remove(key)
                    throw failure
                }
            }
        }

        // Interrupted callers leave the shared refresh running for other lookups.
        val result = try {
            pending.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
        if (Thread.interrupted()) throw InterruptedException()
        return result
    }

    private fun refresh(key: K, stale: Entry<V>?, pending: CompletableFuture<V>, load: () -> V) {
        val result = runCatching {
            try {
                Entry(load(), nanoTime(), lifetimeNanos)
            } catch (failure: IOException) {
                if (stale == null || staleRetryNanos == 0L) throw failure
                Entry(stale.value, nanoTime(), staleRetryNanos)
            }
        }
        synchronized(entries) {
            inFlight.remove(key)
            result.fold(
                onSuccess = { entry ->
                    entries[key] = entry
                    if (entries.size > capacity) {
                        entries.pollFirstEntry()
                    }
                    pending.complete(entry.value)
                },
                onFailure = pending::completeExceptionally,
            )
        }
    }
}
