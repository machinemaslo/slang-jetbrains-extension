package slanglsp.build.engine

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.CapturingProcessRunner
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.util.EnvironmentUtil
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import slanglsp.SlangBundle.message
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.hasSourceName
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderTarget
import slanglsp.build.requirements.MAX_REQUIREMENTS_BYTES
import slanglsp.build.requirements.TARGET_REQUIREMENTS_FILE
import slanglsp.build.targets.ShaderOutput
import slanglsp.discovery.ExecutableFinder

internal const val REQUIREMENTS_FILE = TARGET_REQUIREMENTS_FILE
private const val MAX_REPORT = 16384
internal const val MAX_LAYOUT_REPORT = 1024 * 1024
private val incompatibleTool = Regex(
    """(?i)unsupported (?:\.?version|target|capability|extension|feature|shader model)|""" +
        """(?:version|extension|feature|target|capability|profile).{0,160}?not supported|""" +
        """unknown (?:argument|option|target|attribute|extension|capability)|invalid source language|""" +
        """invalid (?:version|profile|target environment)|requires (?:a newer|shader model)|file not found""",
)
private val checkTimeout = 5.seconds
private val inheritedSettings = setOf(
    "HOME", "USERPROFILE", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR",
    "LANG", "LC_ALL", "DEVELOPER_DIR", "SDKROOT", "CUDA_PATH", "VCTOOLSINSTALLDIR",
)

internal class CheckCommand(val arguments: List<String>, val rejection: Regex, val product: Path? = null)
internal data class CheckTool(val path: Path, val revision: DiskRevision)
internal data class OutputChecks(val tools: Map<String, CheckTool>, val requirements: String?, val prelude: Path? = null)

/** Only fixed tool names on the IDE's absolute PATH. No project-provided command or working directory. */
internal fun outputChecks(project: Project, output: ShaderOutput, reflect: Boolean, compiler: Path? = null): OutputChecks {
    val names = when (output) {
        ShaderOutput.SPIRV -> listOf("spirv-val")
        ShaderOutput.SPIRV_ASM -> listOf("spirv-as", "spirv-val")
        ShaderOutput.DXIL -> listOfNotNull("dxv", "dxc".takeIf { reflect })
        ShaderOutput.DXIL_ASM -> listOf("dxa", "dxv")
        ShaderOutput.DXBC -> listOf("fxc")
        ShaderOutput.PTX -> listOf("ptxas")
        ShaderOutput.LLVM_SHADER_IR -> listOf("opt")
        ShaderOutput.METALLIB -> listOf("xcrun")
        else -> listOfNotNull(sourceTool(output))
    }
    val base = project.basePath?.let(Path::of)
    val directories = ExecutableFinder.directories(EnvironmentUtil.getValue("PATH"), absoluteOnly = true)
        .distinct().take(128)
    val tools = buildMap {
        for (name in names) {
            ProgressManager.checkCanceled()
            val path = ExecutableFinder.find(directories, ExecutableFinder.filename(name)) ?: continue
            try {
                if (base != null && (path.startsWith(base) || path.toRealPath().startsWith(base))) continue
                val revision = DiskRevision.read(path, followLinks = true) ?: continue
                if (revision.regularFile) put(name, CheckTool(path, revision))
            } catch (_: IOException) {
                // A broken optional tool cannot establish validity.
            }
        }
    }
    val requirements = runReadActionBlocking {
        val file = base?.resolve(REQUIREMENTS_FILE)?.let(LocalFileSystem.getInstance()::findFileByNioFile)
            ?: return@runReadActionBlocking null
        if (file.isDirectory || file.`is`(VFileProperty.SYMLINK) || file.length > MAX_REQUIREMENTS_BYTES) return@runReadActionBlocking ""
        FileDocumentManager.getInstance().getDocument(file)?.takeIf { it.textLength <= MAX_REQUIREMENTS_BYTES }?.text.orEmpty()
    }
    return OutputChecks(tools, requirements, compilerPrelude(compiler, output, base))
}

internal fun ShaderTarget.outputDiagnostic(description: String, error: Boolean): ShaderDiagnostic = runReadActionBlocking {
    val document = FileDocumentManager.getInstance().getDocument(file)
    if (document == null || !document.immutableCharSequence.hasSourceName(offset, entry)) {
        return@runReadActionBlocking ShaderDiagnostic(null, 1, 1, description, error)
    }
    val line = document.getLineNumber(offset)
    val column = offset - document.getLineStartOffset(line) + 1
    ShaderDiagnostic(file, line + 1, column, description, error, line + 1, column + entry.length)
}

internal class ToolReport(val exit: Int, val text: String, val truncated: Boolean)

/** Nested compilers must not inherit injected flags, include paths or relative executable searches. */
private fun checkEnvironment(project: Project): Map<String, String> {
    val base = project.basePath?.let(Path::of)
    val environment = EnvironmentUtil.getEnvironmentMap()
    return buildMap {
        for ((key, value) in environment) {
            when (key.uppercase()) {
                in inheritedSettings -> put(key, value)
                "PATH", "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH" -> {
                    val paths = ExecutableFinder.directories(value, absoluteOnly = true)
                        .distinct().take(128).filter { base == null || !it.startsWith(base) }
                    if (paths.isNotEmpty()) put(key, paths.joinToString(File.pathSeparator))
                }
            }
        }
    }
}

/** Drain both streams even after the retained prefix fills. Always close stdin and honor cancellation. */
internal fun CheckTool.runCheck(
    project: Project,
    directory: Path,
    arguments: List<String>,
    limit: Int = MAX_REPORT,
): ToolReport? {
    ProgressManager.checkCanceled()
    if (project.isDisposed || !ProjectTrust.isTrusted(project)) return null
    return try {
        revision.checkCurrent(path, followLinks = true)
        val command = GeneralCommandLine(path.toString()).withCharset(Charsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            .withEnvironment(checkEnvironment(project))
            .withWorkDirectory(directory.toFile()).withParameters(arguments)
        val handler = OSProcessHandler(command)
        try {
            handler.processInput.close()
            val text = StringBuilder()
            var truncated = false
            val runner = CapturingProcessRunner(handler) { output ->
                object : CapturingProcessAdapter(output) {
                    override fun addToOutput(chunk: String, outputType: Key<*>) {
                        if (!ProcessOutputType.isStdout(outputType) && !ProcessOutputType.isStderr(outputType)) return
                        synchronized(text) {
                            val count = minOf(chunk.length, limit - text.length)
                            text.appendRange(chunk, 0, count)
                            if (count < chunk.length) truncated = true
                        }
                    }
                }
            }
            val indicator = ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator()
            val result = runner.runProcess(indicator, checkTimeout.inWholeMilliseconds.toInt(), true)
            if (result.isCancelled) throw ProcessCanceledException()
            ProgressManager.checkCanceled()
            if (result.isTimeout) return null
            revision.checkCurrent(path, followLinks = true)
            ToolReport(result.exitCode, text.toString(), truncated)
        } finally {
            handler.destroyProcess()
        }
    } catch (_: ExecutionException) {
        null
    } catch (_: IOException) {
        null
    }
}

internal sealed interface CheckOutcome {
    class Accepted(val tool: String, val layoutDump: String? = null) : CheckOutcome
    class Rejected(val tool: String, val reason: String) : CheckOutcome
    class Skipped(val reason: String, val retry: Boolean = false) : CheckOutcome
}

internal fun OutputChecks.verify(
    project: Project,
    name: String,
    binary: Path,
    command: CheckCommand,
    dumpRecords: Boolean = false,
): CheckOutcome {
    val tool = tools[name] ?: return CheckOutcome.Skipped(message("build.check.missing", name))
    val report = tool.runCheck(project, binary.parent, command.arguments, if (dumpRecords) MAX_LAYOUT_REPORT else MAX_REPORT)
        ?: return CheckOutcome.Skipped(message("build.check.incomplete", name), retry = true)
    val product = command.product
    // DXA can exit successfully after printing "Assembly failed." without writing a container.
    val assemblyFailed = name == "dxa" && "Assembly failed." in report.text
    if (!assemblyFailed && report.exit == 0 && (product == null || Files.isRegularFile(product) && Files.size(product) > 0)) {
        return CheckOutcome.Accepted(name, report.text.takeIf { dumpRecords && !report.truncated })
    }
    // An unavailable toolchain, a crash, or an unknown option isn't a shader diagnostic.
    val text = report.text.take(MAX_REPORT)
    val rejection = command.rejection.find(text)
    // SPIR-V Tools and ptxas return negative error codes, wrapped to unsigned bytes on POSIX.
    val toolError = when (name) {
        "spirv-as", "spirv-val" -> report.exit in -32..-1 || report.exit in 224..255
        "ptxas" -> report.exit == 255 || report.exit == -1
        "dxa" -> assemblyFailed
        else -> false
    }
    if ((toolError || report.exit in 1..125) && rejection != null && !incompatibleTool.containsMatchIn(text)) {
        val excerpt = text.substring(rejection.range.first).trim().take(600)
            .replace(binary.parent.toString(), ".").replace(Regex("""\s+"""), " ")
        return CheckOutcome.Rejected(name, excerpt)
    }
    return CheckOutcome.Skipped(message("build.check.incomplete", name), retry = true)
}
