package slanglsp.build.engine

import com.intellij.execution.process.ProcessOutput
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.analysis.CodePointLocations
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ValidationOutcome
import slanglsp.build.isToolReport
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.compiler.isStandaloneSlangSource
import slanglsp.language.SlangFileType
import slanglsp.language.dependencies.DependencyKind
import slanglsp.language.dependencies.DependencyReference
import slanglsp.language.dependencies.MODULE_HEADER
import slanglsp.language.dependencies.dependencyReferences

private val machineRecord = Regex("""^[^\t]*\t[^\t]+\t[^\t]*\t(?:\d{1,9}\t){4}""")

/** One build owns the overlay and resolves every reported path before the overlay is deleted. */
internal class ShaderInputs(
    private val target: VirtualFile,
    paths: List<Path>,
    private val scratch: Path,
    private val verifiedInputs: Set<VirtualFile>? = null,
    private val hasMacros: Boolean = false,
) {
    private val files = LocalFileSystem.getInstance()
    private val documents = FileDocumentManager.getInstance()
    private val snapshots = snapshots(paths)
    private val overlay = CompilerSourceOverlay(scratch.resolve("inputs"), snapshots)
    val includes = overlay.includes(paths)
    val source: Path = if (snapshots.isEmpty()) target.toNioPath() else overlay.staged(target.toNioPath())

    private fun snapshots(paths: List<Path>): Map<Path, String> {
        val changes = runReadActionBlocking {
            val unsaved = documents.unsavedDocuments
            buildMap {
                for (document in unsaved) {
                    ProgressManager.checkCanceled()
                    val file = documents.getFile(document) ?: continue
                    if (verifiedInputs != null && file !in verifiedInputs) continue
                    if (file.isValid && file.isInLocalFileSystem) {
                        put(file, document.immutableCharSequence)
                    }
                }
            }
        }
        if (changes.isEmpty()) return emptyMap()
        var remaining = 32L * 1024 * 1024
        fun stage(text: CharSequence): String {
            remaining -= text.length
            if (remaining < 0) throw IOException(message("build.engine.large"))
            return text.toString()
        }
        val edited = changes[target]
        if (edited != null && changes.size == 1) return mapOf(target.toNioPath() to stage(edited))
        val source = edited ?: runReadActionBlocking { documents.getCachedDocument(target)?.immutableCharSequence }
        if (!hasMacros && source != null && isStandaloneSlangSource(target, source)) {
            return if (edited == null) emptyMap() else mapOf(target.toNioPath() to stage(edited))
        }

        // A saved intermediate header would search its own disk directory before any -I
        // overlay. Mirror the literal include/import chain so adjacent edited headers win.
        val pending = ArrayDeque<VirtualFile>()
        val visited = hashSetOf(target)
        val texts = linkedMapOf<Path, String>()
        pending.add(target)
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val file = pending.removeFirst()
            if (visited.size > 2048) throw IOException(message("build.engine.large"))
            val buffer = changes[file] ?: runReadActionBlocking { documents.getDocument(file)?.immutableCharSequence } ?: continue
            val text = stage(buffer)
            val path = file.toNioPath()
            texts[path] = text
            for ((key, references) in dependencyReferences(text)) {
                if (key == MODULE_HEADER) continue
                for (reference in references) {
                    val dependency = resolve(reference, path.parent, paths) ?: continue
                    if (visited.add(dependency)) pending.add(dependency)
                }
            }
        }
        // A macro may produce the operand of #include only when slangc preprocesses it.
        for ((file, text) in changes) {
            if (file in visited || file.fileType !== SlangFileType && file !in verifiedInputs.orEmpty()) continue
            val path = file.toNioPath()
            if (paths.any(path::startsWith)) texts[path] = stage(text)
        }
        if (changes.keys.none { it.toNioPath() in texts }) return emptyMap()
        if (target.toNioPath() !in texts) throw IOException(message("build.engine.invalid"))
        return texts
    }

    private fun resolve(reference: DependencyReference, parent: Path, paths: List<Path>): VirtualFile? {
        for (name in reference.paths()) {
            val path = Path.of(name)
            if (path.isAbsolute) continue
            if (reference.kind != DependencyKind.SYSTEM_HEADER) {
                files.findFileByNioFile(parent.resolve(path).normalize())?.takeUnless(VirtualFile::isDirectory)?.let { return it }
            }
            for (directory in paths) {
                ProgressManager.checkCanceled()
                val file = files.findFileByNioFile(directory.resolve(path).normalize())
                if (file != null && !file.isDirectory) return file
            }
        }
        return null
    }

    fun result(output: ProcessOutput, depfile: Path): ShaderResult {
        val inputs = linkedSetOf(target)
        val dependencies = CompilerSourceOverlay.dependencies(depfile, scratch)
        var complete = source in dependencies
        for (path in dependencies) {
            val file = original(path)
            if (file == null) {
                complete = false
                continue
            }
            // Absolute includes can bypass -I entirely. Never publish or cache a stale success.
            if (overlay.original(path) == null && documents.isFileModified(file)) {
                throw IOException(message("build.engine.unsaved", file.path))
            }
            inputs.add(file)
        }
        val locations = mutableMapOf<VirtualFile, Columns>()
        val result = shaderBuildResult(output) { name, line, column, endLine, endColumn ->
            val file = reportedFile(name)
            val columns = file?.let {
                inputs.add(it)
                locations.getOrPut(it) {
                    Columns(snapshots[it.toNioPath()] ?: runReadActionBlocking { documents.getDocument(it)?.text })
                }
            }
            DiagnosticLocation(
                file, columns?.utf16(line, column) ?: column,
                if (endLine != null && endColumn != null) columns?.utf16(endLine, endColumn) ?: endColumn else null,
            )
        }
        return result.copy(inputs = inputs, completeInputs = complete)
    }

    private fun reportedFile(name: String): VirtualFile? {
        if (name.isEmpty()) return null
        return try {
            original(scratch.resolve(name).normalize())
        } catch (_: InvalidPathException) {
            null
        }
    }

    private fun original(path: Path): VirtualFile? = files.findFileByNioFile(overlay.original(path) ?: path)

    private class Columns(text: String?) {
        private val document = text?.let { DocumentImpl(it) }
        private val locations = document?.let { CodePointLocations(it, it.immutableCharSequence) }

        fun utf16(line: Int, column: Int): Int {
            if (document == null || locations == null || line > document.lineCount) return column
            return locations.clampedOffset(line, column) - document.getLineStartOffset(line - 1) + 1
        }
    }
}

internal data class DiagnosticLocation(val file: VirtualFile?, val column: Int, val endColumn: Int?)

internal fun shaderBuildResult(
    output: ProcessOutput,
    resolve: (String, Int, Int, Int?, Int?) -> DiagnosticLocation,
): ShaderResult {
    // Downstream compilers may mix plain text into the machine-readable Slang stream.
    val (records, text) = (output.stderr.lineSequence() + output.stdout.lineSequence()).partition(machineRecord::containsMatchIn)
    // Tool probes run even when source errors prevent downstream compilation.
    val log = StringBuilder(text.filterNot(::isToolReport).joinToString("\n").trim())
    val diagnostics = diagnoseMissingTools(shaderDiagnostics(records, resolve))
    for (issue in diagnostics.flatMap { listOf(it) + it.notes }) {
        if (log.isNotEmpty()) log.appendLine()
        if (issue.file != null) log.append("${issue.file.path}:${issue.line}:${issue.column}: ")
        issue.code?.let { log.append("[$it] ") }
        log.append(issue.message)
    }
    val success = output.exitCode == 0 && diagnostics.none(ShaderDiagnostic::error)
    if (!success && log.isEmpty()) log.append(message("compiler.exit.code", output.exitCode))
    val outcome = when {
        success -> ValidationOutcome.COMPILED
        diagnostics.any { it.error && it.file != null } -> ValidationOutcome.SOURCE_ERROR
        else -> ValidationOutcome.UNAVAILABLE
    }
    return ShaderResult(outcome, diagnostics, log = log.toString())
}

/** Keep secondary spans and notes attached to their primary diagnostic, even across files. */
internal fun shaderDiagnostics(
    records: List<String>,
    resolve: (String, Int, Int, Int?, Int?) -> DiagnosticLocation,
): List<ShaderDiagnostic> = buildList {
    var primary: ShaderDiagnostic? = null
    val notes = mutableListOf<ShaderDiagnostic>()
    fun flush() {
        primary?.let { add(it.copy(notes = notes.toList())) }
        notes.clear()
    }
    for (record in records) {
        ProgressManager.checkCanceled()
        val fields = record.split('\t', limit = 8)
        val severity = when (fields[1]) {
            "error", "fatal" -> HighlightSeverity.ERROR
            "warning" -> HighlightSeverity.WARNING
            "note", "help", "span" -> HighlightSeverity.WEAK_WARNING
            else -> continue
        }
        val line = fields[3].toInt().coerceAtLeast(1)
        val column = fields[4].toInt().coerceAtLeast(1)
        val endColumn = fields[6].toInt().takeIf { it > 0 }
        val endLine = fields[5].toInt().takeIf { it >= line && endColumn != null && (it > line || endColumn >= column) }
        val location = resolve(fields[2], line, column, endLine, endColumn)
        val issue = ShaderDiagnostic(
            location.file, line, location.column, fields[7], severity === HighlightSeverity.ERROR,
            endLine, location.endColumn, severity, fields[0].ifBlank { null },
        )
        val previous = primary
        if (fields[1] == "span" && previous != null && previous.file == issue.file &&
            previous.line == line && previous.column == issue.column
        ) {
            primary = previous.copy(
                message = issue.message.ifBlank { previous.message },
                endLine = endLine ?: previous.endLine,
                endColumn = issue.endColumn ?: previous.endColumn,
            )
        } else if (severity === HighlightSeverity.WEAK_WARNING && previous != null) {
            if (issue.message.isNotBlank()) notes.add(issue)
        } else {
            flush()
            primary = issue
        }
    }
    flush()
}
