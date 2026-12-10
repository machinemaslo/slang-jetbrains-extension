package slanglsp.server.nativeclient

import com.intellij.openapi.components.Service
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Limit plugin-initiated passive work on the live server; foreground requests never wait on these locks. */
@Service(Service.Level.PROJECT)
internal class BackgroundLspRequests {
    private val server = Mutex()
    private val rechecks = Mutex()

    suspend fun <T> refresh(request: suspend () -> T): T =
        server.withLock { request() }

    // Allow at most one diagnostic request to compete with the semantic worker for the server.
    suspend fun <T> recheck(request: suspend () -> T): T =
        rechecks.withLock { refresh(request) }
}
