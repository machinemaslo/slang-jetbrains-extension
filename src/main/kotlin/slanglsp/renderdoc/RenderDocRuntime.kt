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
    private val environment by lazy { ReplayEnvironment() }
    private val failedImports = linkedMapOf<CaptureRevision, RenderDocInstallation>()

    private var cached: Cached? = null
    private var session: ReplaySession? = null
    private var cleanup: ScheduledFuture<*>? = null
    @Volatile
    private var disposed = false
    @Volatile
    internal var lastTiming: ReplayTiming? = null
        private set

    fun replayCacheBytes() = environment.diskBytes()

    suspend fun retryImport(path: String) {
        replay.withLock { failedImports.keys.removeIf { it.path == path } }
    }

    private fun release(graceful: Boolean, crashed: Boolean = false) {
        cleanup?.cancel(false)
        cleanup = null
        val current = session ?: return
        session = null
        try {
            current.close(graceful, crashed)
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

    internal suspend fun closeSession(clear: Boolean = false) = replay.withLock {
        runInterruptible(Dispatchers.IO) {
            release(true)
            failedImports.clear()
            if (clear) environment.clear()
        }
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
            if (failure.reason !in setOf(Failure.UNAVAILABLE, Failure.BINDINGS, Failure.ISOLATION)) throw failure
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
    ): CaptureMetadata {
        val revision = runInterruptible(Dispatchers.IO) { captureRevision(path) }
        if (canonical && revision.path != path.toString()) throw RenderDocException(Failure.CHANGED, path.toString())
        return replayRequest(
            revision, installation(settings), RenderDocOperation.Inspect,
            this, timeout.coerceIn(10, 600),
        ) { !disposed }
    }

    suspend fun <T> inspectResource(
        revision: CaptureRevision,
        installation: RenderDocInstallation,
        operation: RenderDocOperation<T>,
        owner: Any = this,
        authorized: () -> Boolean,
    ): T = replayRequest(revision, installation, operation, owner, operation.timeoutSeconds, authorized)

    private suspend fun <T> replayRequest(
        revision: CaptureRevision,
        installation: RenderDocInstallation,
        operation: RenderDocOperation<T>,
        owner: Any,
        timeoutSeconds: Long,
        authorized: () -> Boolean,
    ): T = replay.withLock {
        if (operation === RenderDocOperation.Inspect && failedImports[revision] == installation) {
            throw RenderDocException(Failure.EXIT, "previous replay failed")
        }
        requests.incrementAndGet()
        if (operation is RenderDocOperation.Images && !installation.images) throw RenderDocException(Failure.UNSUPPORTED)
        runInterruptible(Dispatchers.IO) {
            fun attempt(cold: Boolean): T = try {
                if (disposed || !authorized()) throw RenderDocException(Failure.CHANGED)
                val current = session
                if (current != null && (current.owner !== owner || current.installation != installation || current.expired())) {
                    release(true)
                }
                val worker = session ?: ReplaySession(owner, installation, environment, cold).also {
                    session = it
                    cleanup = AppExecutorUtil.getAppScheduledExecutorService()
                        .scheduleWithFixedDelay(::checkIdle, 1, 1, TimeUnit.SECONDS)
                }
                worker.request(revision, operation, { !disposed && authorized() }, { timing ->
                    lastTiming = timing
                    if (log.isDebugEnabled) log.debug("RenderDoc ${operation.javaClass.simpleName} ns: $timing")
                }, timeoutSeconds)
            } catch (error: Throwable) {
                release(false, error is RenderDocException && error.reason == Failure.EXIT)
                if (error is RenderDocException && error.reason != Failure.CHANGED) {
                    log.info("RenderDoc ${operation.javaClass.simpleName} failed: ${error.message}")
                }
                throw error
            }
            try {
                attempt(false)
            } catch (error: RenderDocException) {
                if (error.reason != Failure.EXIT || !operation.retryAfterExit || disposed || !authorized()) throw error
                revision.checkCurrent()
                try {
                    attempt(true)
                } catch (retry: RenderDocException) {
                    if (operation === RenderDocOperation.Inspect && retry.reason == Failure.EXIT) {
                        failedImports[revision] = installation
                        if (failedImports.size > 64) failedImports.remove(failedImports.keys.first())
                    }
                    throw retry
                }
            }
        }
    }

    private suspend fun <T> query(
        path: Path,
        settings: RenderDocSettings,
        operation: RenderDocOperation<T>,
    ): T {
        requests.incrementAndGet()
        val host = installation(settings).host
        return replay.withLock {
            runInterruptible(Dispatchers.IO) {
                val revision = captureRevision(path)
                val result = RenderDocWorker.request(host, operation, Path.of(revision.path), operation.timeoutSeconds)
                revision.checkCurrent()
                result
            }
        }
    }
}
