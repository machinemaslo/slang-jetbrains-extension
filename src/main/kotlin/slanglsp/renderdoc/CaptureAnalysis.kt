package slanglsp.renderdoc

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Service(Service.Level.APP)
internal class CaptureAnalysis(scope: CoroutineScope) {
    private val file = PathManager.getSystemDir().resolve("slang/renderdoc/v1.cache")
    private val preferences = service<GpuPreferences>()
    private val imports = CaptureImports(scope, file, { preferences.state }) {
        val options = preferences.state
        service<RenderDocRuntime>().inspect(
            it, options.settings(), canonical = true, timeout = options.timeout.toLong(),
        )
    }

    fun diskBytes(): Long {
        val metadata = if (java.nio.file.Files.exists(file)) java.nio.file.Files.size(file) else 0L
        val frames = file.frameDirectory().toFile().listFiles().orEmpty().sumOf { it.length() }
        return metadata + frames + service<PreviewCache>().store.diskBytes() + service<RenderDocRuntime>().replayCacheBytes()
    }

    suspend fun configure(clear: Boolean) {
        service<RenderDocRuntime>().closeSession(clear || !preferences.state.retain)
        imports.configure(clear)
        if (clear || !preferences.state.retain) service<PreviewCache>().store.clear()
    }

    fun metadata(digest: String) = imports.metadata(digest)

    suspend fun inspect(path: Path, refresh: Boolean = false, expected: CaptureRevision? = null): ImportedCapture {
        if (refresh) service<RenderDocRuntime>().retryImport(path.toString())
        return imports.inspect(path, refresh, expected)
    }

    suspend fun cached(path: Path): ImportedCapture? = imports.cached(path)

    suspend fun cachedDigest(revision: CaptureRevision) = imports.cachedDigest(revision)
}

internal class CaptureImports(
    private val scope: CoroutineScope,
    file: Path,
    private val options: () -> GpuPreferences.State,
    private val inspectFile: suspend (Path) -> CaptureMetadata,
) {
    constructor(scope: CoroutineScope, file: Path, inspectFile: suspend (Path) -> CaptureMetadata) :
        this(scope, file, { GpuPreferences.State() }, inspectFile)

    private class Flight(val task: Deferred<Result<ImportedCapture>>, var subscribers: Int = 0)

    private val flights = mutableMapOf<Pair<CaptureRevision, Boolean>, Flight>()
    private val misses = Mutex()
    private val store by lazy { options().let { CaptureStore(file, it.capacity.coerceIn(1, 128), it.retain) } }

    fun metadata(digest: String) = store.metadata(digest)

    suspend fun cachedDigest(revision: CaptureRevision) = runInterruptible(Dispatchers.IO) {
        store.cachedDigest(revision)
    }

    suspend fun configure(clear: Boolean) = misses.withLock {
        runInterruptible(Dispatchers.IO) {
            val settings = options()
            store.configure(settings.capacity, settings.retain, clear)
        }
    }

    suspend fun cached(path: Path): ImportedCapture? = runInterruptible(Dispatchers.IO) {
        val revision = captureRevision(path)
        store.lookup(revision)?.let { ImportedCapture(revision, it) }
    }

    suspend fun inspect(path: Path, refresh: Boolean = false, expected: CaptureRevision? = null): ImportedCapture {
        val revision = runInterruptible(Dispatchers.IO) { captureRevision(path) }
        if (expected != null && revision != expected) throw RenderDocException(Failure.CHANGED)
        val key = revision to refresh
        val flight = synchronized(flights) {
            flights.getOrPut(key) {
                Flight(scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        Result.success(analyze(revision, refresh))
                    } catch (error: IOException) {
                        Result.failure(error)
                    }
                })
            }.also { it.subscribers++ }
        }
        try {
            return flight.task.await().getOrThrow()
        } finally {
            val last = synchronized(flights) {
                if (--flight.subscribers == 0) flights.remove(key) else null
            }
            last?.task?.cancel()
        }
    }

    private suspend fun analyze(revision: CaptureRevision, refresh: Boolean): ImportedCapture {
        val cached = if (refresh) null else store.lookup(revision)
        if (cached != null) {
            runInterruptible { revision.checkCurrent() }
            return ImportedCapture(revision, cached)
        }
        // A copy waiting behind a cold import can reuse its digest. Hits never wait for replay.
        return misses.withLock {
            val fingerprint = runInterruptible {
                revision.checkCurrent()
                revision.fingerprint()
            }
            val duplicate = if (refresh) null else runInterruptible { store.duplicate(revision, fingerprint) }
            val data = duplicate ?: inspectFile(Path.of(revision.path))
            runInterruptible { revision.checkCurrent() }
            val capture = ImportedCapture(revision, data)
            store.save(capture, fingerprint)
            capture
        }
    }
}
