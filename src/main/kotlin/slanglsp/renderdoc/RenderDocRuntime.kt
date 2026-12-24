package slanglsp.renderdoc

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.annotations.TestOnly

/** Lazy, application-wide native replay boundary. Only pass captures selected or trusted by the user. */
@Service(Service.Level.APP)
internal class RenderDocRuntime : Disposable {
    private val requests = AtomicLong()

    @get:TestOnly
    val requestCount get() = requests.get()

    private val log = Logger.getInstance(RenderDocRuntime::class.java)
    private val discovery = Mutex()
    private val replay = Mutex()
    private var cached: Cached? = null
    private var session: ReplaySession? = null
    private var cleanup: ScheduledFuture<*>? = null
    @Volatile
    private var disposed = false
    @Volatile
    internal var lastTiming: ReplayTiming? = null
        private set

    private fun release(graceful: Boolean) {
        cleanup?.cancel(false)
        cleanup = null
        val current = session ?: return
        session = null
        try {
            current.close(graceful)
        } catch (error: IOException) {
            log.warn("RenderDoc worker cleanup failed", error)
        }
    }

    private fun checkIdle() {
        if (!replay.tryLock()) return
        try {
            if (disposed || session?.expired() == true) release(true)
        } finally {
            replay.unlock()
        }
    }

    override fun dispose() {
        disposed = true
        AppExecutorUtil.getAppExecutorService().execute(::checkIdle)
    }

    internal suspend fun closeSession() = replay.withLock {
        runInterruptible(Dispatchers.IO) { release(true) }
    }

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

    suspend fun inspect(
        path: Path,
        settings: RenderDocSettings = RenderDocSettings(),
        canonical: Boolean = false,
        timeout: Long = RenderDocOperation.Inspect.timeoutSeconds,
    ): CaptureMetadata = query(path, settings, RenderDocOperation.Inspect, canonical, timeout.coerceIn(10, 600))

    suspend fun <T> inspectResource(
        revision: CaptureRevision,
        installation: RenderDocInstallation,
        operation: RenderDocOperation<T>,
        owner: Any = this,
        authorized: () -> Boolean,
    ): T = replay.withLock {
        requests.incrementAndGet()
        if (operation is RenderDocOperation.Images && !installation.images) throw RenderDocException(Failure.UNSUPPORTED)
        runInterruptible(Dispatchers.IO) {
            try {
                if (disposed || !authorized()) throw RenderDocException(Failure.CHANGED)
                val current = session
                if (current != null && (current.owner !== owner || current.installation != installation || current.expired())) {
                    release(true)
                }
                val worker = session ?: ReplaySession(owner, installation).also {
                    session = it
                    cleanup = AppExecutorUtil.getAppScheduledExecutorService()
                        .scheduleWithFixedDelay(::checkIdle, 1, 1, TimeUnit.SECONDS)
                }
                worker.request(revision, operation, { !disposed && authorized() }, { timing ->
                    lastTiming = timing
                    if (log.isDebugEnabled) log.debug("RenderDoc ${operation.javaClass.simpleName} ns: $timing")
                })
            } catch (error: Throwable) {
                release(false)
                if (error is RenderDocException && error.reason != Failure.CHANGED) {
                    log.info("RenderDoc ${operation.javaClass.simpleName} failed: ${error.message}")
                }
                throw error
            }
        }
    }

    private suspend fun <T> query(
        path: Path,
        settings: RenderDocSettings,
        operation: RenderDocOperation<T>,
        canonical: Boolean = false,
        timeout: Long = operation.timeoutSeconds,
    ): T {
        requests.incrementAndGet()
        val host = installation(settings).host
        return replay.withLock {
            runInterruptible(Dispatchers.IO) {
                // Imports are coalesced across projects and must always analyze a fresh revision.
                if (operation === RenderDocOperation.Inspect) release(true)
                val revision = captureRevision(path)
                if (canonical && revision.path != path.toString()) {
                    throw RenderDocException(Failure.CHANGED, path.toString())
                }
                val result = RenderDocWorker.request(host, operation, Path.of(revision.path), timeout)
                revision.checkCurrent()
                result
            }
        }
    }
}
