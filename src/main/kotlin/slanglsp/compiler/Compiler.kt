package slanglsp.compiler

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessRunner
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.annotations.TestOnly
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.captureWithStreamingStdout
import slanglsp.analysis.resolveAgainstProject
import slanglsp.build.MatrixLayout
import slanglsp.discovery.ExecutableLocator
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

/** Project-configured Slang CLI. Callers choose the operation and interpret its output. */
internal class Compiler private constructor(
    val executable: Path,
    val searchPaths: List<Path>,
    val macros: List<String>,
    private val matrixLayout: MatrixLayout,
) {
    fun command(workingDirectory: Path, includes: List<Path> = searchPaths): GeneralCommandLine {
        val command = GeneralCommandLine(executable.toString())
            .withCharset(StandardCharsets.UTF_8)
            .withWorkDirectory(workingDirectory.toFile())
            .withParameters("-lang", "slang")
        if (matrixLayout != MatrixLayout.DEFAULT) command.addParameter(matrixLayout.flag)
        for (macro in macros) {
            command.addParameter("-D$macro")
        }
        for (path in includes) {
            command.addParameters("-I", path.toString())
        }
        return command
    }

    companion object {
        private const val STDIN_CHUNK_CHARS = 8 * 1024
        private val starts = AtomicLong()

        @get:TestOnly
        val processStarts get() = starts.get()

        fun forProject(
            project: Project,
            source: Path,
            settings: SourceAnalysisSettings = ProjectSettings.getInstance(project).sourceAnalysisSettings(),
            searchPathSnapshot: List<String>? = null,
        ): Compiler {
            ProgressManager.checkCanceled()
            val executable = AnalysisTiming.start("compiler discovery", source.toString()).use {
                executable(project, settings)
            }
            return forExecutable(project, executable, searchPathSnapshot ?: searchPaths(project, source, settings), settings)
        }

        fun forExecutable(project: Project, executable: Path, paths: List<String>, settings: SourceAnalysisSettings): Compiler {
            val macros = settings.predefinedMacros.filterNotNull().filter(String::isNotBlank)
            return Compiler(executable, resolveSearchPaths(project, paths), macros, settings.matrixLayout)
        }

        fun resolveSearchPaths(project: Project, paths: List<String>): List<Path> {
            val base = project.basePath?.let(Path::of)
            return paths.map { Path.of(it).resolveAgainstProject(base) }
        }

        fun executable(project: Project, settings: SourceAnalysisSettings): Path {
            val path = siblingCompiler(locateServer(project, settings))
            if (!ExecutableLocator.isExecutable(path)) {
                throw IOException(SlangBundle.message("compiler.executable.not.found", path))
            }
            return path
        }

        fun locateServer(project: Project, settings: SourceAnalysisSettings): Path =
            ExecutableLocator.findSlangd(project, settings)?.let(Path::of)
                ?: throw IOException(SlangBundle.message("compiler.installation.not.found"))

        fun siblingCompiler(server: Path): Path =
            server.toRealPath().resolveSibling(if (SystemInfo.isWindows) "slangc.exe" else "slangc")

        fun searchPaths(
            project: Project,
            source: Path,
            settings: SourceAnalysisSettings,
            workspace: List<String> = workspaceSearchPaths(project, settings),
        ): List<String> = buildSet {
            if (settings.inheritProjectSettings) add(source.parent.toString())
            addAll(settings.additionalIncludePaths.filterNotNull().filter(String::isNotBlank))
            if (settings.inheritProjectSettings) {
                project.basePath?.let(::add)
                addAll(workspace)
            }
        }.toList()

        fun workspaceSearchPaths(project: Project, settings: SourceAnalysisSettings): List<String> =
            if (settings.enableSearchingSubDirectoriesOfWorkspace) {
                runReadActionBlocking { project.service<WorkspaceSearchPaths>().get() }
            } else {
                emptyList()
            }

        /** If supplied, [onStdout] receives stdout instead of retaining it in the returned output. */
        fun run(
            command: GeneralCommandLine,
            source: String?,
            timeoutMillis: Int,
            onStdout: ((String) -> Unit)? = null,
        ): ProcessOutput {
            ProgressManager.checkCanceled()
            val handler = AnalysisTiming.start("compiler process startup", command.exePath).use {
                starts.incrementAndGet()
                OSProcessHandler(command)
            }
            val runner = if (onStdout == null) {
                CapturingProcessRunner(handler)
            } else {
                handler.captureWithStreamingStdout(onStdout)
            }
            val writer = source?.takeUnless(String::isEmpty)?.let { text ->
                ApplicationManager.getApplication().executeOnPooledThread {
                    try {
                        val output = handler.processInput
                        if (text.length <= STDIN_CHUNK_CHARS) {
                            output.use { it.write(text.toByteArray(StandardCharsets.UTF_8)) }
                        } else {
                            output.bufferedWriter(StandardCharsets.UTF_8).use { stream ->
                                for (start in text.indices step STDIN_CHUNK_CHARS) {
                                    stream.write(text, start, minOf(STDIN_CHUNK_CHARS, text.length - start))
                                }
                            }
                        }
                    } catch (failure: IOException) {
                        throw UncheckedIOException(failure)
                    }
                }
            }
            try {
                val closeFailure = if (writer == null) {
                    try {
                        handler.processInput.close()
                        null
                    } catch (failure: IOException) {
                        failure
                    }
                } else {
                    null
                }
                val indicator = ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator()
                val output = runner.runProcess(indicator, timeoutMillis, true)
                ProgressManager.checkCanceled()
                if (output.isCancelled) {
                    throw ProcessCanceledException()
                }
                if (output.isTimeout) {
                    throw IOException(SlangBundle.message("compiler.timeout"))
                }
                if (output.exitCode == 0) {
                    // Report stdin failures only if the compiler itself succeeded.
                    if (closeFailure != null) throw ExecutionException(UncheckedIOException(closeFailure))
                    try {
                        writer?.get()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ProcessCanceledException()
                    }
                }
                return output
            } finally {
                handler.destroyProcess()
                writer?.cancel(true)
            }
        }
    }
}
