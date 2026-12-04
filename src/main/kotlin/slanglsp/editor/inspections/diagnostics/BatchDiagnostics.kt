package slanglsp.editor.inspections.diagnostics

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.ModuleSourceSnapshots
import slanglsp.discovery.ExecutableLocator
import slanglsp.language.ModuleDirectives

/**
 * Explicit, bounded batch validation. Slangd's unversioned, change-only push diagnostics cannot establish completion
 * for a clean/unchanged file. Use its sibling compiler.
 */
internal object BatchDiagnostics {
    private const val TIMEOUT_MILLIS = 10000

    @JvmOverloads
    @Throws(Exception::class)
    fun check(
        input: BatchDiagnosticsAnnotator.Input,
        timeoutMillis: Int = TIMEOUT_MILLIS
    ): List<BatchDiagnosticsAnnotator.Problem> {
        ProgressManager.checkCanceled()
        val project = input.file.project
        val state = input.settings
        val compiler =
            AnalysisTiming.start("compiler discovery", input.path.toString()).use {
                val server =
                    ExecutableLocator.findSlangd(project, state) ?: throw IOException("Slang installation not found")
                val compiler =
                    Path.of(server).toRealPath().resolveSibling(if (SystemInfo.isWindows) "slangc.exe" else "slangc")
                if (!Files.isRegularFile(compiler) || !Files.isExecutable(compiler)) {
                    throw IOException("Slang compiler not found: $compiler")
                }
                compiler
            }
        val base = project.basePath?.let(Path::of)
        val includes = input.searchPaths.map { path ->
            val include = Path.of(path)
            if (include.isAbsolute || base == null) include else base.resolve(include)
        }
        val command = GeneralCommandLine(compiler.toString())
            .withCharset(StandardCharsets.UTF_8)
            .withParameters("-lang", "slang", "-enable-machine-readable-diagnostics")
        for (macro in state.predefinedMacros.filterNotNull().filter(String::isNotBlank)) {
            command.addParameter("-D$macro")
        }

        AnalysisTiming.start("compiler execution", input.path.toString()).use {
            if (ModuleDirectives.header(input.text)?.primary == false) {
                return checkImplementation(command, input, includes, timeoutMillis)
            }
            command.withWorkDirectory(input.path.parent.toFile())
            for (path in includes) {
                command.addParameters("-I", path.toString())
            }
            command.addParameters("-no-codegen", "--", "-")
            return run(command, input.text, timeoutMillis)
        }
    }

    private fun checkImplementation(
        command: GeneralCommandLine,
        input: BatchDiagnosticsAnnotator.Input,
        includes: List<Path>,
        timeoutMillis: Int,
    ): List<BatchDiagnosticsAnnotator.Problem> {
        val sources = runReadActionBlocking {
            if (!input.file.isValid || input.document.modificationStamp != input.stamp) {
                throw IOException(SlangBundle.message("inspection.batch.changed"))
            }
            ModuleSourceSnapshots.collect(ModuleSourceSnapshots.Source(input.file, input.document))
                ?.values?.associateBy { it.file.virtualFile.toNioPath().toAbsolutePath().normalize() }
        } ?: throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))

        val root = sources.keys.first()
        val source = input.path.toAbsolutePath().normalize()
        if (sources.keys.any { it.root != root.root }) {
            throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))
        }

        val temp = FileUtil.createTempDirectory("slang-module-", null)
        try {
            val scratch = temp.toPath().toRealPath()
            val workspace = scratch.resolve("sources")
            fun staged(path: Path): Path = workspace.resolve(root.root.relativize(path))

            val originals = sources.map { (path, snapshot) ->
                ProgressManager.checkCanceled()
                val destination = staged(path)
                Files.createDirectories(destination.parent)
                Files.writeString(destination, snapshot.text, StandardCharsets.UTF_8)
                destination to path
            }.toMap()

            command.withWorkDirectory(root.parent.toFile())
            for (directory in (listOf(root.parent) + includes + sources.keys.map(Path::getParent)).distinct()) {
                val absolute = directory.toAbsolutePath().normalize()
                if (absolute.root == root.root) {
                    val overlay = staged(absolute)
                    if (Files.isDirectory(overlay)) {
                        command.addParameters("-I", overlay.toString())
                    }
                }
                command.addParameters("-I", directory.toString())
            }

            // A compiled module is front-end output. Its depfile proves the implementation
            // was active and that the compiler saw the staged editor snapshot.
            val dependencies = scratch.resolve("module.d")
            command.addParameters(
                "-notes-disable", "88",
                "-depfile", dependencies.toString(),
                "-o", scratch.resolve("checked.slang-module").toString(),
                "--", staged(root).toString(),
            )
            val problems = run(command, null, timeoutMillis)
            if (!runReadActionBlocking { sources.values.all { it.isCurrent() } }) {
                throw IOException(SlangBundle.message("inspection.batch.changed"))
            }
            if (problems.none { it.severity === HighlightSeverity.ERROR } &&
                (!Files.exists(dependencies) || !containsDependency(Files.readString(dependencies), staged(source)))) {
                throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))
            }

            return problems.map { problem ->
                val path = problem.file.takeIf(String::isNotEmpty)?.let { Path.of(it).toAbsolutePath().normalize() }
                val original = originals[path]
                if (original == null) problem else problem.copy(file = original.toString())
            }
        } finally {
            FileUtil.delete(temp)
        }
    }

    private fun containsDependency(depfile: String, path: Path): Boolean {
        val dependencies = depfile.substringAfter(": ", "")
        return DEPENDENCY.findAll(dependencies).any { dependency ->
            val file = dependency.value.replace("\\ ", " ")
            Path.of(file).toAbsolutePath().normalize() == path
        }
    }

    private val DEPENDENCY = Regex("""(?:\\ |[^\s])+""")

    @JvmStatic
    @Throws(Exception::class)
    fun run(command: GeneralCommandLine, source: String?, timeoutMillis: Int): List<BatchDiagnosticsAnnotator.Problem> {
        ProgressManager.checkCanceled()
        val handler =
            AnalysisTiming.start("compiler process startup", command.exePath).use {
                CapturingProcessHandler(command)
            }
        val writer =
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    handler.processInput.use { stream ->
                        if (source != null) {
                            stream.write(source.toByteArray(StandardCharsets.UTF_8))
                        }
                    }
                } catch (failure: IOException) {
                    throw UncheckedIOException(failure)
                }
            }
        try {
            val indicator = ProgressManager.getInstance().progressIndicator
            val output =
                handler.runProcessWithProgressIndicator(indicator ?: EmptyProgressIndicator(), timeoutMillis, true)
            ProgressManager.checkCanceled()
            if (output.isCancelled) {
                throw ProcessCanceledException()
            }
            if (output.isTimeout) {
                throw IOException("Slang analysis timed out")
            }
            if (output.exitCode == 0) {
                try {
                    writer.get()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ProcessCanceledException()
                }
            }
            val diagnostics = output.stderr + output.stdout
            val problems = parse(diagnostics)
            if (output.exitCode != 0 && problems.none { it.severity === HighlightSeverity.ERROR }) {
                throw IOException(
                    if (diagnostics.isBlank()) "Slang compiler exited with code ${output.exitCode}"
                    else diagnostics.trim())
            }
            return problems
        } finally {
            handler.destroyProcess()
            writer.cancel(true)
        }
    }

    @Throws(IOException::class)
    fun parse(diagnostics: String): List<BatchDiagnosticsAnnotator.Problem> {
        val problems = ArrayList<BatchDiagnosticsAnnotator.Problem>()
        for (line in diagnostics.lineSequence()) {
            if (line.isBlank()) {
                continue
            }
            val fields = line.split('\t', limit = 8)
            if (fields.size != 8) {
                throw IOException("Unrecognized Slang diagnostic: $line")
            }
            val severity =
                when (fields[1]) {
                    "error",
                    "fatal" -> HighlightSeverity.ERROR
                    "warning" -> HighlightSeverity.WARNING
                    "note",
                    "help" -> HighlightSeverity.WEAK_WARNING
                    else -> null
                }
            if (fields[1] == "span") {
                // The primary span carries the detailed message (e.g. the missing identifier).
                if (problems.isNotEmpty()) {
                    val previous = problems.last()
                    if (previous.file == fields[2] &&
                        previous.line == fields[3].toInt() &&
                        previous.column == fields[4].toInt()) {
                        problems[problems.size - 1] =
                            BatchDiagnosticsAnnotator.Problem(
                                previous.file,
                                previous.line,
                                previous.column,
                                previous.endLine,
                                previous.endColumn,
                                previous.severity,
                                fields[7])
                    }
                }
            } else if (severity != null) {
                problems.add(
                    BatchDiagnosticsAnnotator.Problem(
                        fields[2],
                        fields[3].toInt(),
                        fields[4].toInt(),
                        fields[5].toInt(),
                        fields[6].toInt(),
                        severity,
                        fields[7]))
            }
        }
        return problems.toList()
    }
}
