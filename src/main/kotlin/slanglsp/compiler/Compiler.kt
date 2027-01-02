package slanglsp.compiler

import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.resolveAgainstProject
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderCompiler
import slanglsp.build.engine.CompilerOperation
import slanglsp.build.engine.CompilerPriority
import slanglsp.discovery.ExecutableLocator
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

/** The configured server identifies the SDK installation. Only the worker loads the library. */
internal class Compiler private constructor(
    private val project: Project,
    val executable: Path,
    val searchPaths: List<Path>,
    val macros: List<String>,
    private val matrixLayout: MatrixLayout,
) {
    fun arguments(includes: List<Path>): List<String> = buildList {
        add("-lang")
        add("slang")
        if (matrixLayout != MatrixLayout.DEFAULT) add(matrixLayout.flag)
        for (macro in macros) add("-D$macro")
        for (path in includes) {
            add("-I")
            add(path.toString())
        }
    }

    fun analyze(
        source: Path,
        timeoutMillis: Int,
        operation: CompilerOperation = CompilerOperation.CHECK,
        includes: List<Path> = searchPaths,
        snapshots: Map<Path, String> = emptyMap(),
        depfile: Path? = null,
        priority: CompilerPriority = CompilerPriority.BACKGROUND,
    ): ProcessOutput {
        require(operation != CompilerOperation.BUILD)
        require((operation == CompilerOperation.MODULE || operation == CompilerOperation.WITNESSES) == (depfile != null))
        val args = buildList {
            addAll(arguments(includes.map { source.parent.resolve(it).normalize() }))
            if (depfile != null) {
                Files.deleteIfExists(depfile)
                Files.deleteIfExists(depfile.resolveSibling("${depfile.fileName.toString().removeSuffix(".d")}.slang-module"))
                add(depfile.toString())
            }
            add("--")
            add(source.toString())
        }
        val worker = project.service<ShaderCompiler>().worker
        return worker.compile(
            executable, args, snapshots, operation = operation, priority = priority, budget = timeoutMillis.milliseconds,
        ).diagnostics
    }

    companion object {
        fun forProject(
            project: Project,
            source: Path,
            settings: SourceAnalysisSettings = ProjectSettings.getInstance(project).sourceAnalysisSettings(),
            searchPathSnapshot: List<String>? = null,
        ): Compiler {
            ProgressManager.checkCanceled()
            val server = AnalysisTiming.start("compiler discovery", source.toString()).use { executable(project, settings) }
            return forExecutable(project, server, searchPathSnapshot ?: searchPaths(project, source, settings), settings)
        }

        fun forExecutable(project: Project, executable: Path, paths: List<String>, settings: SourceAnalysisSettings): Compiler {
            val macros = settings.predefinedMacros.filterNotNull().filter(String::isNotBlank)
            return Compiler(project, executable, resolveSearchPaths(project, paths), macros, settings.matrixLayout)
        }

        fun resolveSearchPaths(project: Project, paths: List<String>): List<Path> {
            val base = project.basePath?.let(Path::of)
            return paths.map { Path.of(it).resolveAgainstProject(base) }
        }

        fun executable(project: Project, settings: SourceAnalysisSettings): Path = locateServer(project, settings).toRealPath()

        fun locateServer(project: Project, settings: SourceAnalysisSettings): Path =
            ExecutableLocator.findSlangd(project, settings)?.let(Path::of)
                ?: throw IOException(SlangBundle.message("compiler.installation.not.found"))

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
    }
}
