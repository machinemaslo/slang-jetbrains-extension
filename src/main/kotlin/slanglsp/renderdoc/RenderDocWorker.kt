package slanglsp.renderdoc

import com.intellij.execution.process.ProcessIOExecutorService
import com.intellij.openapi.util.SystemInfo
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import slanglsp.analysis.terminateTreeAndWait

private val isolatedPaths = listOf(
    "HOME", "XDG_DATA_HOME", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "TMPDIR", "TEMP", "TMP",
)

private val replayModules = listOf(
    "rd_replay", "metadata", "analysis", "shader_reflection", "graph_inputs", "transfers", "bindings", "dxil",
    "previews", "detail", "descriptors", "pipeline_state", "texture_detail", "replacement",
)

internal data class ReplayHost(val executable: Path, val standalone: Boolean, val modules: Path? = null)

/** All process waits and workspace cleanup run off the EDT. */
internal object RenderDocWorker {
    fun <T> request(
        host: ReplayHost,
        operation: RenderDocOperation<T>,
        path: Path? = null,
        timeout: Long = operation.timeoutSeconds,
    ): T = temporaryDirectory { work ->
        val command = command(host, work, false)
        Files.writeString(work.resolve("request.json"), operation.request(host, path))
        runProcess(command, timeout)
        readReply(work, operation)
    }

    fun command(host: ReplayHost, work: Path, persistent: Boolean, compiler: Boolean = false): ProcessBuilder {
        val script = copyHelper(if (compiler) "compile_preview.py" else "worker.py", work)
        if (!compiler) for (module in replayModules) {
            copyHelper("$module.py", work)
        }
        val flag = if (host.standalone) "-I" else "--python"
        val command = ProcessBuilder(buildList {
            if (SystemInfo.isLinux) {
                add("/bin/sh")
                add(copyHelper("replay-linux.sh", work).toString())
                add(Files.createDirectories(work.resolve(".renderdoc")).toString())
            }
            add(host.executable.toString())
            add(flag)
            add(script.toString())
        })
        command.directory(work.toFile()).redirectErrorStream(true)
        command.environment().apply {
            remove("PYTHONPATH")
            remove("PYTHONHOME")
            put("PYTHONNOUSERSITE", "1")
            put("SLANG_RENDERDOC_WORK", work.toString())
            put("SLANG_RENDERDOC_SESSION", if (persistent) "1" else "0")
            for (name in isolatedPaths) {
                put(name, work.toString())
            }
            if (SystemInfo.isWindows) {
                put("APPDATA", work.toString())
                put("LOCALAPPDATA", work.toString())
            }
            if (!host.standalone) {
                if (SystemInfo.isLinux) put("QT_QPA_PLATFORM", "offscreen")
                copyHelper("UI.config", Files.createDirectories(work.resolve("qrenderdoc")))
            }
        }
        return command
    }

    fun <T> readReply(
        work: Path,
        operation: RenderDocOperation<T>,
        started: Instant? = null,
        report: ((ReplayTiming) -> Unit)? = null,
    ): T {
        val reply = work.resolve("reply.json")
        if (!Files.isRegularFile(reply, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw RenderDocException(Failure.PROTOCOL, "reply.json")
        }
        val bytes = Files.newInputStream(reply).use { it.readNBytes(MAX_REPLY_BYTES + 1) }
        return operation.reply(bytes, work) { times ->
            fun value(key: String) = times.get(key)?.asLong ?: 0L
            val startup = if (started == null) 0L else {
                (value("entry") - started.epochSecond * 1_000_000_000 - started.nano).coerceAtLeast(0L)
            }
            report?.invoke(ReplayTiming(startup, value("init"), value("file"), value("open"), value("seek"), value("readback")))
        }
    }

    private fun copyHelper(name: String, directory: Path): Path {
        val target = directory.resolve(name)
        val resource = checkNotNull(javaClass.getResourceAsStream("/renderdoc/$name"))
        resource.use { Files.copy(it, target) }
        return target
    }

    fun commandVersion(executable: Path): String = temporaryDirectory { work ->
        val command = ProcessBuilder(executable.toString(), "version").directory(work.toFile())
        runProcess(command, 5).diagnostics()
    }

    @OptIn(ExperimentalPathApi::class)
    private inline fun <T> temporaryDirectory(block: (Path) -> T): T {
        val work = Files.createTempDirectory("slang-renderdoc-")
        try {
            return block(work)
        } finally {
            work.deleteRecursively()
        }
    }

    internal fun runProcess(command: ProcessBuilder, timeoutSeconds: Long): WorkerProcess {
        val child = WorkerProcess(command)
        val process = child.process
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) throw child.failure(Failure.TIMEOUT)
            if (process.exitValue() != 0) throw child.failure(Failure.EXIT)
            return child
        } finally {
            process.terminateTreeAndWait()
        }
    }
}

internal data class ReplayTiming(
    val startup: Long,
    val initialization: Long,
    val file: Long,
    val open: Long,
    val seek: Long,
    val readback: Long,
)

/** Drain output even after the diagnostic limit so a noisy driver cannot fill its pipe. */
internal class WorkerProcess(command: ProcessBuilder) {
    private val mountMarker = command.environment()["SLANG_RENDERDOC_WORK"]?.takeIf { SystemInfo.isLinux }
        ?.let { Path.of(it, ".renderdoc", ".mounted") }
    val process: Process = try {
        command.redirectErrorStream(true).start()
    } catch (error: IOException) {
        throw RenderDocException(Failure.START, command.command().first(), error)
    }
    private val output = StringBuilder()
    private val drained = CountDownLatch(1)

    init {
        ProcessIOExecutorService.INSTANCE.execute(::drainOutput)
        process.outputStream.close()
    }

    private fun drainOutput() {
        try {
            process.inputStream.reader().use { stream ->
                val chars = CharArray(2048)
                while (true) {
                    val count = stream.read(chars)
                    if (count < 0) break
                    synchronized(output) {
                        output.appendRange(chars, 0, count)
                        if (output.length > 4096) output.delete(0, output.length - 4096)
                    }
                }
            }
        } catch (_: IOException) {
            // Process termination can close the pipe mid-read.
        } finally {
            drained.countDown()
        }
    }

    fun diagnostics(): String {
        if (!process.isAlive) drained.await(100, TimeUnit.MILLISECONDS)
        return synchronized(output) { output.toString().trim() }
    }

    fun failure(reason: Failure): RenderDocException {
        val status = if (process.isAlive) "pid=${process.pid()}" else "exit=${process.exitValue()}"
        val failedMount = reason == Failure.EXIT && mountMarker != null && !Files.exists(mountMarker)
        return RenderDocException(if (failedMount) Failure.ISOLATION else reason, "$status ${diagnostics()}".trim())
    }
}
