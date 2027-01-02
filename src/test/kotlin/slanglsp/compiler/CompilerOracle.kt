package slanglsp.compiler

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessRunner
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.SystemInfo
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.captureWithStreamingStdout

internal fun Compiler.Companion.siblingCompiler(server: Path): Path =
    server.toRealPath().resolveSibling(if (SystemInfo.isWindows) "slangc.exe" else "slangc")

internal fun Compiler.command(workingDirectory: Path): GeneralCommandLine =
    GeneralCommandLine(Compiler.siblingCompiler(executable).toString())
        .withCharset(StandardCharsets.UTF_8)
        .withWorkDirectory(workingDirectory.toFile())
        .withParameters(arguments(searchPaths))

/** Independent process for comparison with the distributed compiler in tests only. */
internal class CompilerOracle private constructor() {
    companion object {
        private const val STDIN_CHUNK_CHARS = 8 * 1024

        /** If supplied, [onStdout] receives stdout instead of retaining it in the returned output. */
        fun run(
            command: GeneralCommandLine,
            source: String?,
            timeoutMillis: Int,
            onStdout: ((String) -> Unit)? = null,
        ): ProcessOutput {
            ProgressManager.checkCanceled()
            val handler = AnalysisTiming.start("compiler process startup", command.exePath).use {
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
