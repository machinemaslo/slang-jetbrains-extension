package slanglsp.editor.inspections.diagnostics

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.util.io.FileUtil
import java.io.IOException
import java.nio.file.Path
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.ModuleSourceSnapshots
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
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
        val compiler = Compiler.forProject(input.file.project, input.path, input.settings, input.searchPaths)
        AnalysisTiming.start("compiler execution", input.path.toString()).use {
            if (ModuleDirectives.header(input.text)?.primary == false) {
                return checkImplementation(compiler, input, timeoutMillis)
            }
            val command = compiler.command(input.path.parent)
                .withParameters("-enable-machine-readable-diagnostics", "-no-codegen", "--", "-")
            return collectProblems(command, input.text, timeoutMillis)
        }
    }

    private fun checkImplementation(
        compiler: Compiler,
        input: BatchDiagnosticsAnnotator.Input,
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
            val overlay = CompilerSourceOverlay(scratch.resolve("sources"), sources.mapValues { it.value.text })
            val includes = overlay.includes(listOf(root.parent) + compiler.searchPaths + sources.keys.map(Path::getParent))

            // A compiled module is front-end output. Its depfile proves the implementation
            // was active and that the compiler saw the staged editor snapshot.
            val dependencies = scratch.resolve("module.d")
            val command = compiler.command(root.parent, includes).withParameters(
                "-enable-machine-readable-diagnostics",
                "-notes-disable", "88",
                "-depfile", dependencies.toString(),
                "-o", scratch.resolve("checked.slang-module").toString(),
                "--", overlay.staged(root).toString(),
            )
            val problems = collectProblems(command, null, timeoutMillis)
            if (!runReadActionBlocking { sources.values.all { it.isCurrent() } }) {
                throw IOException(SlangBundle.message("inspection.batch.changed"))
            }
            if (problems.none { it.severity === HighlightSeverity.ERROR } &&
                overlay.staged(source) !in CompilerSourceOverlay.dependencies(dependencies, root.parent)) {
                throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))
            }

            return problems.map { problem ->
                val path = problem.file.takeIf(String::isNotEmpty)?.let { Path.of(it).toAbsolutePath().normalize() }
                val original = path?.let(overlay::original)
                if (original == null) problem else problem.copy(file = original.toString())
            }
        } finally {
            FileUtil.delete(temp)
        }
    }

    private fun collectProblems(
        command: GeneralCommandLine,
        source: String?,
        timeoutMillis: Int,
    ): List<BatchDiagnosticsAnnotator.Problem> {
        val output = Compiler.run(command, source, timeoutMillis)
        val diagnostics = output.stderr + output.stdout
        val problems = parse(diagnostics)
        if (output.exitCode != 0 && problems.none { it.severity === HighlightSeverity.ERROR }) {
            val message = diagnostics.ifBlank { SlangBundle.message("compiler.exit.code", output.exitCode) }
            throw IOException(message.trim())
        }
        return problems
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
