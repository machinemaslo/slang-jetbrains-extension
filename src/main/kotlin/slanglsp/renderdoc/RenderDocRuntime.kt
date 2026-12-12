package slanglsp.renderdoc

import com.intellij.openapi.components.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lazy, application-wide native replay boundary. Only pass captures selected or trusted by the user. */
@Service(Service.Level.APP)
internal class RenderDocRuntime {
    private val discovery = Mutex()
    private val replay = Mutex()
    private var cached: Cached? = null

    private data class Cached(
        val settings: RenderDocSettings,
        val result: Result<RenderDocInstallation>,
        val expires: Long,
    )

    suspend fun installation(
        settings: RenderDocSettings = RenderDocSettings(),
        refresh: Boolean = false,
    ): RenderDocInstallation = discovery.withLock {
        cached?.takeIf { !refresh && it.settings == settings && System.nanoTime() - it.expires < 0 }?.let {
            return@withLock it.result.getOrThrow()
        }
        cached = null
        val result = try {
            Result.success(runInterruptible(Dispatchers.IO) { discoverRenderDoc(settings) })
        } catch (failure: RenderDocException) {
            // A missing installation should not start a Python process per filesystem event.
            // Never cache cancellation, transient worker crashes or replay errors.
            if (failure.reason != Failure.UNAVAILABLE && failure.reason != Failure.BINDINGS) throw failure
            Result.failure(failure)
        }
        val ttl = if (result.isSuccess) TimeUnit.MINUTES.toNanos(5) else TimeUnit.SECONDS.toNanos(30)
        cached = Cached(settings, result, System.nanoTime() + ttl)
        result.getOrThrow()
    }

    /** Opens the container without creating a replay controller or hashing the entire file. */
    suspend fun header(path: Path, settings: RenderDocSettings = RenderDocSettings()): CaptureHeader =
        query(path, settings, RenderDocOperation.Header)

    suspend fun inspect(path: Path, settings: RenderDocSettings = RenderDocSettings()): CaptureMetadata =
        query(path, settings, RenderDocOperation.Inspect)

    private suspend fun <T> query(path: Path, settings: RenderDocSettings, operation: RenderDocOperation<T>): T {
        val host = installation(settings).host
        return replay.withLock {
            runInterruptible(Dispatchers.IO) {
                val file = path.toRealPath()
                val before = Files.readAttributes(file, BasicFileAttributes::class.java)
                if (!before.isRegularFile) throw RenderDocException(Failure.OPEN, file.toString())
                val result = RenderDocWorker.request(host, operation, file)
                val after = Files.readAttributes(file, BasicFileAttributes::class.java)
                if (before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime() ||
                    before.fileKey() != after.fileKey()
                ) throw RenderDocException(Failure.CHANGED, file.toString())
                result
            }
        }
    }
}
