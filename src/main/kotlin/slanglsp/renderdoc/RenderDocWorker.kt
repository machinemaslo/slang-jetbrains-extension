package slanglsp.renderdoc

import com.intellij.openapi.util.SystemInfo
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import slanglsp.analysis.terminateTreeAndWait

private val isolatedPaths = listOf(
    "HOME", "XDG_DATA_HOME", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "TMPDIR", "TEMP", "TMP",
)

internal data class ReplayHost(val executable: Path, val standalone: Boolean, val modules: Path? = null)

/** Call only from an interruptible IO context. Native replay and Python never enter the IDE process. */
internal object RenderDocWorker {
    fun <T> request(
        host: ReplayHost,
        operation: RenderDocOperation<T>,
        path: Path? = null,
        timeout: Long = operation.timeoutSeconds,
    ): T = temporaryDirectory { work ->
        val script = copyHelper("worker.py", work)
        copyHelper("rd_replay.py", work)
        copyHelper("metadata.py", work)
        copyHelper("analysis.py", work)
        Files.writeString(work.resolve("request.json"), operation.request(host, path))
        val flag = if (host.standalone) "-I" else "--python"
        val command = ProcessBuilder(host.executable.toString(), flag, script.toString())
        command.directory(work.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        command.environment().apply {
            remove("PYTHONPATH")
            remove("PYTHONHOME")
            put("PYTHONNOUSERSITE", "1")
            put("SLANG_RENDERDOC_WORK", work.toString())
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
        runProcess(command, timeout)
        val reply = work.resolve("reply.json")
        if (!Files.isRegularFile(reply)) throw RenderDocException(Failure.PROTOCOL, "reply.json")
        operation.reply(Files.newInputStream(reply).use { it.readNBytes(MAX_REPLY_BYTES + 1) })
    }

    private fun copyHelper(name: String, directory: Path): Path {
        val target = directory.resolve(name)
        val resource = checkNotNull(javaClass.getResourceAsStream("/renderdoc/$name"))
        resource.use { Files.copy(it, target) }
        return target
    }

    fun commandVersion(executable: Path): String = temporaryDirectory { work ->
        val output = work.resolve("version.txt")
        val command = ProcessBuilder(executable.toString(), "version").directory(work.toFile())
        runProcess(command.redirectOutput(output.toFile()), 5)
        Files.newInputStream(output).use { it.readNBytes(8192) }.decodeToString()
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

    internal fun runProcess(command: ProcessBuilder, timeoutSeconds: Long) {
        val process = try {
            command.redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (error: IOException) {
            throw RenderDocException(Failure.START, command.command().first(), error)
        }
        try {
            process.outputStream.close()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) throw RenderDocException(Failure.TIMEOUT)
            if (process.exitValue() != 0) throw RenderDocException(Failure.EXIT, process.exitValue().toString())
        } finally {
            process.terminateTreeAndWait()
        }
    }
}
