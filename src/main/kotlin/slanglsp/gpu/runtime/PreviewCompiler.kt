package slanglsp.gpu.runtime

import com.google.gson.Gson
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Base64
import java.util.concurrent.TimeUnit
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.terminateTreeAndWait
import slanglsp.renderdoc.RenderDocWorker
import slanglsp.renderdoc.ReplayHost
import slanglsp.renderdoc.WorkerProcess

internal data class PreviewToolchain(val executable: Path, val compiler: DiskRevision, val library: DiskRevision?)

internal fun previewToolchain(compiler: Path): PreviewToolchain {
    val executable = compiler.toRealPath()
    val library = executable.resolveSibling(System.mapLibraryName("slang-compiler"))
    return PreviewToolchain(
        executable, DiskRevision.read(executable, followLinks = true) ?: throw IOException(),
        DiskRevision.read(library, followLinks = true),
    )
}

/** One worker per dialog. The library comes only from the configured compiler installation. */
internal class PreviewCompiler(private val host: ReplayHost) : AutoCloseable {
    private var work: Path? = null
    private var process: Process? = null
    private var installation: PreviewToolchain? = null
    private var sequence = 0
    private var unavailable = false
    val pid get() = process?.pid()

    @Synchronized
    fun compile(compiler: Path, arguments: List<String>): ByteArray? {
        val toolchain = previewToolchain(compiler)
        if (installation != toolchain) {
            close()
            installation = toolchain
            unavailable = false
        }
        if (unavailable || toolchain.library?.regularFile != true) return null
        val library = toolchain.executable.resolveSibling(System.mapLibraryName("slang-compiler"))
        if (process?.isAlive != true || sequence == 256) close()
        return try {
            val root = work ?: Files.createTempDirectory("slang-compiler-").also { work = it }
            val child = process ?: run {
                val command = RenderDocWorker.command(host, root, true, compiler = true)
                command.environment()["SLANG_PREVIEW_LIBRARY"] = library.toString()
                WorkerProcess(command).process.also { process = it }
            }
            val number = ++sequence
            val input = Files.writeString(root.resolve("args.tmp"), Gson().toJson(arguments))
            Files.move(input, root.resolve("$number.json"), ATOMIC_MOVE)
            val output = root.resolve("$number.result")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!Files.exists(output)) {
                if (child.waitFor(3, TimeUnit.MILLISECONDS) || System.nanoTime() >= deadline) throw IOException()
            }
            if (Files.size(output) > 4_194_304) throw IOException()
            val bytes = Files.readAllBytes(output)
            Files.delete(output)
            Files.delete(root.resolve("$number.json"))
            if (bytes.size < 20 || bytes[0] != 3.toByte() || bytes[1] != 2.toByte() ||
                bytes[2] != 35.toByte() || bytes[3] != 7.toByte()
            ) throw CompilationError(bytes.decodeToString())
            bytes
        } catch (error: CompilationError) {
            throw error
        } catch (error: InterruptedException) {
            close()
            throw error
        } catch (_: IOException) {
            close()
            unavailable = true
            null
        }
    }

    @Synchronized
    override fun close() {
        process?.terminateTreeAndWait()
        process = null
        work?.toFile()?.deleteRecursively()
        work = null
        sequence = 0
    }

    private class CompilationError(message: String) : IOException(message)
}

internal fun compilePreview(compiler: Path, build: ShaderBuild, text: String) =
    compilePreview(compiler, build, mapOf(build.source to text))

internal fun compilePreview(
    compiler: Path, build: ShaderBuild, texts: Map<String, String>, worker: PreviewCompiler? = null,
): String {
    if (!build.previewable || texts.keys != build.inputs.keys || texts.values.sumOf { it.length.toLong() } > 32_000_000) {
        throw IOException()
    }
    val directory = Files.createTempDirectory("slang-preview-")
    try {
        val paths = texts.keys.map { Path.of(it) }
        val folders = build.includeRoots.map { name ->
            val ancestor = paths.firstOrNull { it.toString().replace('\\', '/').startsWith("$name/") }
                ?: throw IOException()
            generateSequence(ancestor.parent) { it.parent }.firstOrNull {
                it.toString().replace('\\', '/') == name
            } ?: throw IOException()
        }
        val root = generateSequence(paths.first().parent) { it.parent }.firstOrNull { parent ->
            paths.all { it.isAbsolute && it.normalize() == it && it.startsWith(parent) } && folders.all { it.startsWith(parent) }
        } ?: throw IOException()
        val overlay = directory.resolve("inputs")
        for ((path, text) in texts) {
            val copy = overlay.resolve(root.relativize(Path.of(path)))
            Files.createDirectories(copy.parent)
            Files.writeString(copy, text, java.nio.file.StandardOpenOption.CREATE_NEW)
        }
        val source = overlay.resolve(root.relativize(Path.of(build.source)))
        val output = directory.resolve("preview.spv")
        val log = directory.resolve("compiler.log")
        val arguments = buildList {
            add(source.toString())
            addAll(build.options)
            for (folder in folders) {
                add("-I")
                add(overlay.resolve(root.relativize(folder)).toString())
            }
        }
        worker?.compile(compiler, arguments)?.let { return Base64.getEncoder().encodeToString(it) }
        val process = ProcessBuilder(buildList {
            add(compiler.toString())
            addAll(arguments)
            add("-o")
            add(output.toString())
        })
            .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw IOException()
            if (process.exitValue() != 0) throw IOException(Files.newInputStream(log).use { it.readNBytes(2048).decodeToString() })
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        if (Files.size(output) !in 20..4_194_304) throw IOException()
        return Base64.getEncoder().encodeToString(Files.readAllBytes(output))
    } finally {
        directory.toFile().deleteRecursively()
    }
}
