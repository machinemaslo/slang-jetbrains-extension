package slanglsp.renderdoc

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import slanglsp.analysis.terminateTreeAndWait

/** Access is serialized by RenderDocRuntime. A process belongs to exactly one project and installation. */
@OptIn(ExperimentalPathApi::class)
internal class ReplaySession(
    val owner: Any, val installation: RenderDocInstallation, environment: ReplayEnvironment? = null, cold: Boolean = false,
) {
    private val work = Files.createTempDirectory("slang-renderdoc-")
    private val profile = environment?.prepare(installation, work, cold)
    private var sequence = 0L
    private var child: WorkerProcess? = null
    private var expires = 0L
    private var valid: () -> Boolean = { false }
    val alive get() = child?.process?.isAlive == true

    fun expired(now: Long = System.nanoTime()): Boolean =
        !alive || now - expires >= 0 || !valid()

    fun <T> request(
        revision: CaptureRevision,
        operation: RenderDocOperation<T>,
        authorized: () -> Boolean,
        report: (ReplayTiming) -> Unit,
        timeoutSeconds: Long = operation.timeoutSeconds,
    ): T {
        val interactive = operation is RenderDocOperation.Images || operation is RenderDocOperation.Detail ||
            operation is RenderDocOperation.Bindings
        require(interactive || operation === RenderDocOperation.Inspect)
        val host = installation.host
        val directory = Files.createDirectory(work.resolve((++sequence).toString()))
        val request = operation.request(host, Path.of(revision.path), revision.token(), directory).encodeToByteArray()
        if (request.size > MAX_REPLY_BYTES) throw RenderDocException(Failure.PROTOCOL, "request size")
        val pending = Files.write(directory.resolve("request.tmp"), request)
        val command = if (child == null) RenderDocWorker.command(host, work, true) else null
        fun checkAccess() {
            if (!authorized()) throw RenderDocException(Failure.CHANGED)
            revision.checkCurrent()
        }
        checkAccess()
        Files.move(pending, directory.resolve("request.json"), StandardCopyOption.ATOMIC_MOVE)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        val started = command?.let { Instant.now() }
        val worker = child ?: WorkerProcess(checkNotNull(command)).also { child = it }
        val reply = directory.resolve("reply.json")
        var checkAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
        while (!Files.exists(reply)) {
            val now = System.nanoTime()
            if (now - deadline >= 0) throw worker.failure(Failure.TIMEOUT)
            if (now - checkAt >= 0) {
                checkAccess()
                checkAt = now + TimeUnit.MILLISECONDS.toNanos(200)
            }
            if (worker.process.waitFor(2, TimeUnit.MILLISECONDS) && !Files.exists(reply)) {
                throw worker.failure(Failure.EXIT)
            }
        }
        val result = RenderDocWorker.readReply<T>(directory, operation, started, report)
        directory.deleteRecursively()
        checkAccess()
        valid = {
            try {
                authorized() && captureRevision(Path.of(revision.path)) == revision
            } catch (_: IOException) {
                false
            }
        }
        expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        return result
    }

    fun close(graceful: Boolean, crashed: Boolean = false) {
        try {
            val process = child?.process ?: return
            try {
                if (graceful && process.isAlive) {
                    Files.createFile(work.resolve("stop"))
                    if (process.waitFor(1, TimeUnit.SECONDS) && process.exitValue() == 0) profile?.publish()
                }
                if (crashed || !process.isAlive && process.exitValue() != 0) profile?.discard()
            } finally {
                process.terminateTreeAndWait()
            }
        } finally {
            work.deleteRecursively()
        }
    }
}
