package slanglsp.build

import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import slanglsp.analysis.DiskRevision
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.shaderOutput

/** Reported compiler candidate and, for DXC, its adjacent validator if present. */
internal data class DownstreamCompiler(
    val path: Path,
    val compiler: DiskRevision,
    val validator: DiskRevision?,
    val validatorPath: Path?,
) {
    fun predates(started: FileTime) = compiler.predates(started) && validator?.predates(started) != false

    fun current() = this == downstreamAt(path, validatorPath)
}

private fun downstreamAt(path: Path, validatorPath: Path?): DownstreamCompiler? {
    if (!path.isAbsolute) return null
    return try {
        val compiler = DiskRevision.read(path, followLinks = true)?.takeIf { it.regularFile } ?: return null
        val validator = validatorPath?.let { DiskRevision.read(it, followLinks = true) }
        DownstreamCompiler(path, compiler, validator, validatorPath)
    } catch (_: IOException) {
        null
    }
}

/** Read the SDK's report from the actual build. Never search PATH or start a process on the editor thread. */
internal fun downstreamCompiler(stderr: String, target: String): DownstreamCompiler? {
    val tool = shaderOutput(target)?.downstream ?: return null
    val prefix = "$tool path: "
    val line = stderr.lineSequence().singleOrNull { it.startsWith(prefix) } ?: return null
    return try {
        val path = Path.of(line.removePrefix(prefix))
        downstreamAt(path, if (tool == "dxc") path.resolveSibling(System.mapLibraryName("dxil")) else null)
    } catch (_: InvalidPathException) {
        null
    }
}

private val toolReports = ShaderOutput.entries.mapNotNull { it.downstream }.toSet().map { "$it path: " }

internal fun isToolReport(line: String) = toolReports.any { line.startsWith(it) }
