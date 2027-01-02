package slanglsp.build.engine

import com.intellij.execution.process.ProcessIOExecutorService
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.annotations.TestOnly
import slanglsp.SlangBundle.message
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.terminateTreeAndWait
import slanglsp.build.DownstreamCompiler
import slanglsp.build.downstreamCompiler

private const val PROTOCOL = 0x534c4703
private const val MAX_FRAME = 40 shl 20
private val totalRequests = AtomicLong()

@get:TestOnly
internal val compilerRequests: Long get() = totalRequests.get()

private fun bundledHost(): Path? {
    if (ApplicationManager.getApplication().isUnitTestMode) return System.getProperty("slang.test.worker")?.let(Path::of)
    val arch = if (System.getProperty("os.arch") in setOf("arm64", "aarch64")) "arm64" else "x64"
    val os = when {
        SystemInfo.isWindows -> "windows"
        SystemInfo.isMac -> "osx"
        SystemInfo.isLinux -> "linux"
        else -> return null
    }
    val jar = PathManager.getJarPathForClass(CompilerWorker::class.java) ?: return null
    val platform = if (SystemInfo.isMac) "universal-osx" else "$arch-$os"
    return Path.of(jar).parent?.parent?.resolve("native/compiler/$platform")
        ?.resolve(if (SystemInfo.isWindows) "worker.exe" else "worker")
}

internal data class CompilerSdk(val server: Path, val path: Path, val library: DiskRevision)

internal enum class CompilerOperation(val wire: Int) {
    BUILD(1), CHECK(2), PREPROCESS(3), MODULE(4), WITNESSES(5),
}

private data class CheckRequest(val server: Path, val arguments: List<String>, val snapshots: Map<Path, String>)

internal fun compilerSdk(server: Path): CompilerSdk {
    val bin = server.parent
    val name = System.mapLibraryName("slang-compiler")
    val paths = buildList {
        add(bin.resolve(name))
        if (bin.endsWith("bin")) bin.parent?.resolve("lib")?.resolve(name)?.let(::add)
    }
    for (path in paths) {
        val revision = DiskRevision.read(path, followLinks = true) ?: continue
        if (revision.regularFile) return CompilerSdk(server, path, revision)
    }
    throw IOException(message("build.engine.sdk.missing", bin))
}

internal class WorkerOutput(
    val diagnostics: ProcessOutput,
    val reads: Set<Path>,
    val misses: Set<Path>,
    val retire: Boolean,
    val downstream: DownstreamCompiler?,
)

/** The SDK global session is single-threaded. Only its current caller can cancel the child. */
internal class CompilerWorker(
    private val project: Project,
    private val host: Path? = bundledHost(),
    private val timeout: Duration = 15.seconds,
) {
    private val channel = CompilerQueue<WorkerOutput>()
    private val child = AtomicReference<Process>()
    private var owner: CompilerSdk? = null
    private val loadedTools = mutableMapOf<String, DownstreamCompiler>()
    @Volatile
    private var sequence = 0

    @Volatile
    private var disposed = false

    @get:TestOnly
    val process: Process? get() = child.get()

    @get:TestOnly
    val requests: Int get() = sequence

    @set:TestOnly
    @Volatile
    var onRequest: ((CompilerOperation, List<String>) -> Unit)? = null

    fun stop(dispose: Boolean = false) {
        if (dispose) disposed = true
        child.getAndSet(null)?.destroyForcibly()
    }

    private fun trusted() = !disposed && !project.isDisposed && ProjectTrust.isTrusted(project)

    fun compile(
        server: Path,
        arguments: List<String>,
        snapshots: Map<Path, String>,
        downstreamTarget: String? = null,
        operation: CompilerOperation = CompilerOperation.BUILD,
        priority: CompilerPriority = CompilerPriority.USER,
        budget: Duration? = null,
    ): WorkerOutput {
        if (host == null || !Files.isExecutable(host)) throw IOException(message("build.engine.worker.missing"))
        val started = System.nanoTime()
        val key = if (operation == CompilerOperation.CHECK) CheckRequest(server, arguments, snapshots) else null
        val bytes = 2L * (arguments.sumOf { it.length.toLong() } + snapshots.values.sumOf { it.length.toLong() })
        fun checkDeadline() {
            if (System.nanoTime() - started >= (budget ?: timeout).inWholeNanoseconds) {
                throw IOException(message("compiler.timeout"))
            }
        }
        return channel.run(priority, key, bytes, ::checkDeadline) {
            if (!trusted()) throw IOException(message("build.trust.required"))
            val tools = compilerSdk(server)
            // A global session can retain downstream libraries across requests.
            if (owner != tools || loadedTools.values.any { !it.current() }) {
                stop()
                owner = tools
            }
            val id = sequence + 1
            val request = encode(id, operation, arguments, snapshots) ?: throw IOException(message("build.engine.large"))
            ProgressManager.checkCanceled()
            if (!trusted()) throw IOException(message("build.trust.required"))
            val existing = child.get()?.takeIf { it.isAlive }
            if (existing == null) loadedTools.clear()
            val worker = existing ?: ProcessBuilder(host.toString(), tools.path.toString(), server.parent.toString())
                .directory(host.parent.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start().also(child::set)
            var complete = false
            try {
                if (!trusted()) throw IOException(message("build.trust.required"))
                sequence = id
                totalRequests.incrementAndGet()
                onRequest?.invoke(operation, arguments)
                val reply = ProcessIOExecutorService.INSTANCE.submit<WorkerOutput> {
                    val input = DataInputStream(worker.inputStream)
                    if (existing == null) {
                        val hello = input.frame(136)
                        verify(hello.text(128).isNotBlank() && hello.available() == 0)
                    }
                    DataOutputStream(worker.outputStream).apply {
                        writeInt(request.size)
                        write(request)
                        flush()
                    }
                    input.frame(MAX_FRAME).decode(id, Path.of(arguments.last()), downstreamTarget, operation)
                }
                val deadline = System.nanoTime() + timeout.inWholeNanoseconds
                while (System.nanoTime() < deadline) {
                    ProgressManager.checkCanceled()
                    checkDeadline()
                    if (!trusted()) throw IOException(message("build.trust.required"))
                    try {
                        val result = reply.get(10, TimeUnit.MILLISECONDS)
                        checkDeadline()
                        ProgressManager.checkCanceled()
                        if (!trusted() || compilerSdk(server) != tools || child.get() !== worker) {
                            throw IOException(message("build.engine.worker.failed"))
                        }
                        if (downstreamTarget != null && result.downstream != null) {
                            loadedTools[downstreamTarget] = result.downstream
                        }
                        if (result.retire) child.compareAndSet(worker, null)
                        complete = true
                        return@run result
                    } catch (_: TimeoutException) {
                        // Check cancellation while either pipe may be blocked.
                    } catch (failure: ExecutionException) {
                        throw IOException(message("build.engine.worker.failed"), failure.cause)
                    }
                }
                throw IOException(message("build.engine.worker.failed"))
            } finally {
                if (!complete) {
                    child.compareAndSet(worker, null)
                    worker.terminateTreeAndWait()
                }
            }
        }.also {
            if (!trusted()) throw IOException(message("build.trust.required"))
        }
    }
}

private fun encode(id: Int, operation: CompilerOperation, arguments: List<String>, snapshots: Map<Path, String>): ByteArray? {
    if (arguments.size !in 3..8192 || snapshots.size > 2048) return null
    val buffer = ByteArrayOutputStream()
    val output = DataOutputStream(buffer)
    fun append(value: String): Boolean {
        if (value.length > MAX_FRAME - buffer.size() || '\u0000' in value) return false
        val bytes = value.encodeToByteArray()
        if (bytes.size + 4 > MAX_FRAME - buffer.size()) return false
        output.writeInt(bytes.size)
        output.write(bytes)
        return true
    }
    output.writeInt(PROTOCOL)
    output.writeInt(id)
    output.writeInt(operation.wire)
    output.writeInt(arguments.size)
    for (argument in arguments) if (!append(argument)) return null
    output.writeInt(snapshots.size)
    for ((path, text) in snapshots) {
        ProgressManager.checkCanceled()
        if (!append(path.toString()) || !append(text)) return null
    }
    return if (buffer.size() <= MAX_FRAME) buffer.toByteArray() else null
}

private fun verify(condition: Boolean) {
    if (!condition) throw IOException()
}

private fun DataInputStream.frame(maximum: Int): DataInputStream {
    val size = readInt()
    verify(size in 4..maximum)
    val frame = DataInputStream(ByteArray(size).also(::readFully).inputStream())
    verify(frame.readInt() == PROTOCOL)
    return frame
}

private fun DataInputStream.payload(limit: Int): ByteArray {
    val size = readInt()
    verify(size in 0..minOf(available(), limit))
    return ByteArray(size).also(::readFully)
}

private fun DataInputStream.text(limit: Int) = payload(limit).decodeToString(throwOnInvalidSequence = true)

private fun DataInputStream.paths(): Set<Path> = buildSet {
    val count = readInt()
    verify(count in 0..2048)
    repeat(count) {
        val path = try {
            Path.of(text(4096))
        } catch (failure: InvalidPathException) {
            throw IOException(failure)
        }
        verify(path.isAbsolute && path.parent != null && path.normalize() == path && add(path))
    }
}

private fun DataInputStream.decode(id: Int, source: Path, downstreamTarget: String?, operation: CompilerOperation): WorkerOutput {
    verify(readInt() == id)
    val status = readInt()
    val diagnostics = text(if (operation == CompilerOperation.WITNESSES) 16 shl 20 else 1 shl 20)
    val stdout = text(if (operation == CompilerOperation.PREPROCESS) 16 shl 20 else 0)
    val reads = paths()
    val misses = paths()
    val retire = readInt()
    verify(retire in 0..1 && available() == 0)
    verify(misses.none(reads::contains))
    verify(status == 0 && source in reads || status == 1 && diagnostics.isNotBlank())
    val output = ProcessOutput().apply {
        exitCode = status
        appendStdout(stdout)
        appendStderr(diagnostics)
    }
    val downstream = downstreamTarget?.let { downstreamCompiler(diagnostics, it) }
    return WorkerOutput(output, reads, misses, retire == 1, downstream)
}
