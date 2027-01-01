package slanglsp.build.engine

import com.intellij.execution.ExecutionException
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.analysisSettings
import slanglsp.build.downstreamCompiler
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.artifactDetails
import slanglsp.build.targets.shaderOutput
import slanglsp.compiler.Compiler
import slanglsp.language.isAsciiIdentifier

private val compileTimeout = 30.seconds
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
): ShaderResult {
    val options = variant.snapshot()
    val directory = PathManager.getSystemDir().resolve("slang/build")
    val format = shaderOutput(options.target)?.takeIf { it.suffix.isNotBlank() && options.isValid() }
        ?: throw IOException(message("build.engine.invalid"))
    val suffix = format.suffix
    val destination = if (validation) null else directory.resolve("shader-${UUID.randomUUID()}.$suffix")
    try {
        return withContext(Dispatchers.IO) {
            coroutineToIndicator {
                checkTrust(project)
                val compiler = shaderCompiler(project, target, options)
                val scratch = Files.createTempDirectory(Files.createDirectories(directory), "shader-")
                try {
                    if (destination != null) expireArtifacts(directory)
                    val binary = scratch.toRealPath().resolve("shader.$suffix")
                    val plan = checks ?: outputChecks(project, format, reflect, compiler.executable)
                    val compiled = compile(project, compiler, target, options, binary)
                    if (!compiled.success) return@coroutineToIndicator compiled
                    val result = plan.checkOutput(project, format, binary, target, options, compiled, reflect)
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
    } catch (failure: ExecutionException) {
        throw IOException(failure)
    }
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
): ShaderResult {
    val scratch = binary.parent
    val source = target.file.toNioPath()
    val paths = compiler.searchPaths.map { source.parent.resolve(it).normalize() }.distinct()
    // Macro includes have no literal path for ShaderInputs to follow. Let it stage edited
    // neighbours even when the recorded command relied entirely on source-relative lookup.
    val localOverlay = !variant.inheritProjectSettings && source.parent !in paths
    val snapshotPaths = if (localOverlay) listOf(source.parent) + paths else paths
    val inputs = ShaderInputs(target.file, snapshotPaths, scratch)
    val depfile = scratch.resolve("shader.d")
    // Only a moved source needs the fallback to adjacent files on disk.
    val includes = when {
        !localOverlay -> inputs.includes
        inputs.source == source -> paths
        else -> inputs.includes.filterNot { it == inputs.source.parent }
    }
    val command = compiler.command(scratch, includes).withParameters(
        "-enable-machine-readable-diagnostics",
        "-entry", target.entry,
        "-stage", target.stage,
        "-target", variant.target,
    )
    if (variant.profile.isNotEmpty()) command.addParameters("-profile", variant.profile)
    shaderOutput(variant.target)?.downstream?.let { command.addParameter("-get-$it-path") }
    command.addParameters(variant.codeGenerationFlags())
    command.addParameters(
        "-depfile", depfile.toString(),
        "-o", binary.toString(),
        "--", inputs.source.toString(),
    )
    checkTrust(project)
    val output = Compiler.run(command, null, compileTimeout.inWholeMilliseconds.toInt())
    val result = inputs.result(output, depfile)
    ProgressManager.checkCanceled()
    checkTrust(project)
    if (result.success && (!Files.isRegularFile(binary) || Files.size(binary) == 0L)) {
        throw IOException(message("build.engine.no.output"))
    }
    if (!result.success) return result
    val downstream = downstreamCompiler(output.stderr, variant.target)
    return if (downstream == null) result else result.copy(downstream = downstream)
}
