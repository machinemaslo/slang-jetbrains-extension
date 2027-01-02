package slanglsp.build.engine

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationOutcome
import slanglsp.build.analysisSettings
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.artifactDetails
import slanglsp.build.targets.shaderOutput
import slanglsp.compiler.Compiler
import slanglsp.language.isAsciiIdentifier

private val artifactName = Regex("""shader-[a-f0-9-]{36}""")
private val artifactSuffixes = ShaderOutput.entries.map { it.suffix }.filterTo(hashSetOf()) { it.isNotBlank() }
private val lastCleanup = AtomicLong()

/** Keep links from recent Build sessions usable without accumulating binaries indefinitely. */
private fun expireArtifacts(directory: Path) {
    val previous = lastCleanup.get()
    val now = System.currentTimeMillis()
    if (now - previous < 1.days.inWholeMilliseconds || !lastCleanup.compareAndSet(previous, now)) return
    val cutoff = Instant.now().minus(7.days.toJavaDuration())
    try {
        Files.newDirectoryStream(directory, "shader-*").use { paths ->
            for (path in paths) {
                ProgressManager.checkCanceled()
                val name = path.fileName.toString()
                if (name.substringAfterLast('.', "") in artifactSuffixes && artifactName.matches(name.substringBeforeLast('.')) &&
                    Files.getLastModifiedTime(path).toInstant() < cutoff
                ) {
                    Files.deleteIfExists(path)
                }
            }
        }
    } catch (_: IOException) {
        // A locked or concurrently removed artifact can wait until the next manual build.
    }
}

internal suspend fun compileShader(
    project: Project,
    target: ShaderTarget,
    variant: ShaderVariant,
    validation: Boolean,
    reflect: Boolean = false,
    checks: OutputChecks? = null,
    verifiedInputs: Set<VirtualFile>? = null,
    timing: ((String) -> Unit)? = null,
    worker: CompilerWorker = project.service<ShaderCompiler>().worker,
    priority: CompilerPriority = CompilerPriority.USER,
): ShaderResult {
    val options = variant.snapshot()
    val directory = PathManager.getSystemDir().resolve("slang/build")
    val format = shaderOutput(options.target)?.takeIf { options.isValid() }
        ?: throw IOException(message("build.engine.invalid"))
    // Slang 2026.22 can abort during cuobj frontend checks without an explicit output path.
    val suffix = format.suffix.ifEmpty { if (format == ShaderOutput.CUOBJ) "cubin" else "check" }
    val destination = if (validation || format.frontendOnly) null else directory.resolve("shader-${UUID.randomUUID()}.$suffix")
    try {
        return withContext(Dispatchers.IO) {
            coroutineToIndicator {
                checkTrust(project)
                val compiler = shaderCompiler(project, target, options)
                val scratch = Files.createTempDirectory(Files.createDirectories(directory), "shader-")
                try {
                    if (destination != null) expireArtifacts(directory)
                    val binary = scratch.toRealPath().resolve("shader.$suffix")
                    val plan = checks ?: outputChecks(project, format, reflect || target.stage == "compute", compiler.executable)
                    val source = target.file.toNioPath()
                    val paths = compiler.searchPaths.map { source.parent.resolve(it).normalize() }.distinct()
                    val localOverlay = !options.inheritProjectSettings && source.parent !in paths
                    val snapshotPaths = if (localOverlay) listOf(source.parent) + paths else paths
                    timing?.invoke("toolsAndScratch")
                    val inputs = ShaderInputs(target.file, snapshotPaths, binary.parent, verifiedInputs, compiler.macros.isNotEmpty())
                    timing?.invoke("snapshots")
                    fun run(frontend: Boolean) = compile(
                        project, compiler, target, options, binary, frontend, inputs, timing, worker, paths, format,
                        priority,
                    )
                    val compiled = run(format.frontendOnly)
                    if (format.frontendOnly) return@coroutineToIndicator compiled
                    if (!compiled.success) {
                        if (!validation || !compiled.missingBackend()) return@coroutineToIndicator compiled
                        val frontend = run(true)
                        if (!frontend.success) return@coroutineToIndicator frontend
                        return@coroutineToIndicator frontend.copy(
                            log = "${compiled.log}\n${frontend.log}",
                            checkSummary = "${compiled.log}\n${frontend.checkSummary}",
                            retryCheck = true,
                        )
                    }
                    val result = plan.checkOutput(project, format, binary, target, options, compiled, reflect, timing)
                    timing?.invoke("decode")
                    ProgressManager.checkCanceled()
                    checkTrust(project)
                    if (!result.success || destination == null) return@coroutineToIndicator result
                    val details = artifactDetails(binary, options.target)
                    val log = when {
                        details == null -> result.log
                        result.log.isBlank() -> details
                        else -> "${result.log}\n$details"
                    }
                    result.copy(output = Files.move(binary, destination), log = log)
                } finally {
                    FileUtil.delete(scratch.toFile())
                }
            }
        }
    } catch (cancelled: CancellationException) {
        // Cancellation can win the dispatch back to the caller after the binary was moved.
        if (destination != null) withContext(NonCancellable + Dispatchers.IO) { FileUtil.delete(destination.toFile()) }
        throw cancelled
    } catch (failure: InvalidPathException) {
        throw IOException(message("build.engine.invalid"), failure)
    }
}

private fun ShaderResult.missingBackend(): Boolean {
    val errors = diagnostics.filter { it.error }
    return unavailable && errors.isNotEmpty() && errors.all { it.code == "E00100" || it.code == "E52002" }
}

private fun checkTrust(project: Project) {
    if (project.isDisposed || !ProjectTrust.isTrusted(project)) throw IOException(message("build.trust.required"))
}

private fun shaderCompiler(project: Project, target: ShaderTarget, variant: ShaderVariant): Compiler {
    val file = target.file
    if (!file.isValid || !file.isInLocalFileSystem || file.isDirectory || !target.entry.isAsciiIdentifier() ||
        !target.stage.isAsciiIdentifier() || !variant.isValid()
    ) {
        throw IOException(message("build.engine.invalid"))
    }
    val compiler = Compiler.forProject(project, file.toNioPath(), analysisSettings(project, variant))
    if (compiler.macros.any { it.any(Char::isISOControl) } || compiler.searchPaths.any { it.toString().any(Char::isISOControl) }) {
        throw IOException(message("build.engine.invalid"))
    }
    return compiler
}

private fun compile(
    project: Project,
    compiler: Compiler,
    target: ShaderTarget,
    variant: ShaderVariant,
    binary: Path,
    frontendOnly: Boolean,
    inputs: ShaderInputs,
    timing: ((String) -> Unit)?,
    worker: CompilerWorker,
    paths: List<Path>,
    format: ShaderOutput,
    priority: CompilerPriority,
): ShaderResult {
    val flags = compiler.arguments(paths).toMutableList()
    flags.addAll(listOf(
        "-enable-machine-readable-diagnostics",
        "-entry", target.entry,
        "-stage", target.stage,
        "-target", variant.target,
    ))
    if (variant.profile.isNotEmpty()) flags.addAll(listOf("-profile", variant.profile))
    if (frontendOnly) {
        flags.add("-no-codegen")
    } else {
        format.downstream?.let { flags.add("-get-$it-path") }
    }
    flags.addAll(variant.codeGenerationFlags())
    checkTrust(project)
    if (frontendOnly) Files.deleteIfExists(binary)
    flags.addAll(listOf("-o", binary.toString(), "--", target.file.toNioPath().toString()))
    val downstreamTarget = format.id.takeIf { !frontendOnly && format.downstream != null }
    val reply = worker.compile(compiler.executable, flags, inputs.snapshots, downstreamTarget, priority = priority)
    timing?.invoke("compiler")
    val result = inputs.result(reply)
    timing?.invoke("depfile")
    ProgressManager.checkCanceled()
    checkTrust(project)
    if (!result.success) return result
    if (frontendOnly) {
        val summary = message("build.check.frontend", variant.target)
        return result.copy(
            outcome = ValidationOutcome.FRONTEND, checkSummary = summary,
            log = if (result.log.isBlank()) summary else "${result.log}\n$summary",
        )
    }
    if (!Files.isRegularFile(binary) || Files.size(binary) == 0L) {
        throw IOException(message("build.engine.no.output"))
    }
    return if (reply.downstream == null) result else result.copy(downstream = reply.downstream)
}
