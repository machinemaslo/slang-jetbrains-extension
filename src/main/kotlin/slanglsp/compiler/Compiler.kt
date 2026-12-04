package slanglsp.compiler

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.discovery.ExecutableLocator
import slanglsp.settings.project.ProjectSettings

/** Project-configured Slang CLI. Callers choose the operation and interpret its output. */
internal class Compiler private constructor(
    val executable: Path,
    val searchPaths: List<Path>,
    private val macros: List<String>,
) {
    fun command(workingDirectory: Path, includes: List<Path> = searchPaths): GeneralCommandLine {
        val command = GeneralCommandLine(executable.toString())
            .withCharset(StandardCharsets.UTF_8)
            .withWorkDirectory(workingDirectory.toFile())
            .withParameters("-lang", "slang")
        for (macro in macros) {
            command.addParameter("-D$macro")
        }
        for (path in includes) {
            command.addParameters("-I", path.toString())
        }
        return command
    }

    companion object {
        private val WORKSPACE_PATHS = Key.create<CachedValue<List<String>>>("slang.compiler.workspace.paths")

        fun forProject(
            project: Project,
            source: Path,
            settings: ProjectSettings.State = ProjectSettings.getInstance(project).state,
            searchPathSnapshot: List<String>? = null,
        ): Compiler {
            ProgressManager.checkCanceled()
            val executable = AnalysisTiming.start("compiler discovery", source.toString()).use {
                val server = ExecutableLocator.findSlangd(project, settings)
                    ?: throw IOException(SlangBundle.message("compiler.installation.not.found"))
                val compiler = Path.of(server).toRealPath().resolveSibling(if (SystemInfo.isWindows) "slangc.exe" else "slangc")
                if (!Files.isRegularFile(compiler) || !Files.isExecutable(compiler)) {
                    throw IOException(SlangBundle.message("compiler.executable.not.found", compiler))
                }
                compiler
            }
            val base = project.basePath?.let(Path::of)
            val paths = searchPathSnapshot ?: searchPaths(project, source, settings)
            val includes = paths.map { path ->
                val include = Path.of(path)
                if (include.isAbsolute || base == null) include else base.resolve(include)
            }
            return Compiler(executable, includes, settings.predefinedMacros.filterNotNull().filter(String::isNotBlank))
        }

        fun searchPaths(project: Project, source: Path, settings: ProjectSettings.State): List<String> = buildSet {
            add(source.parent.toString())
            addAll(settings.additionalIncludePaths.filterNotNull().filter(String::isNotBlank))
            project.basePath?.let(::add)
            if (settings.enableSearchingSubDirectoriesOfWorkspace) {
                addAll(runReadActionBlocking { workspacePaths(project) })
            }
        }.toList()

        private fun workspacePaths(project: Project): List<String> =
            CachedValuesManager.getManager(project).getCachedValue(
                project,
                WORKSPACE_PATHS,
                {
                    val scope = GlobalSearchScope.projectScope(project)
                    val directories = buildSet {
                        for (extension in listOf("slang", "slangh")) {
                            for (file in FilenameIndex.getAllFilesByExt(project, extension, scope)) {
                                if (file.isInLocalFileSystem) {
                                    add(file.parent.path)
                                }
                            }
                        }
                    }
                    CachedValueProvider.Result.create(
                        directories.toList(),
                        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                        ProjectRootModificationTracker.getInstance(project),
                    )
                },
                false,
            )

        /** Returns completed output, including nonzero exits; cancellation and timeouts stop the process. */
        fun run(command: GeneralCommandLine, source: String?, timeoutMillis: Int): ProcessOutput {
            ProgressManager.checkCanceled()
            val handler = AnalysisTiming.start("compiler process startup", command.exePath).use {
                CapturingProcessHandler(command)
            }
            val writer = ApplicationManager.getApplication().executeOnPooledThread {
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
                val indicator = ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator()
                val output = handler.runProcessWithProgressIndicator(indicator, timeoutMillis, true)
                ProgressManager.checkCanceled()
                if (output.isCancelled) {
                    throw ProcessCanceledException()
                }
                if (output.isTimeout) {
                    throw IOException(SlangBundle.message("compiler.timeout"))
                }
                if (output.exitCode == 0) {
                    try {
                        writer.get()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ProcessCanceledException()
                    }
                }
                return output
            } finally {
                handler.destroyProcess()
                writer.cancel(true)
            }
        }
    }
}
