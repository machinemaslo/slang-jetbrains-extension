package slanglsp.highlighting.branches

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.io.FileUtil
import java.nio.file.Path
import slanglsp.analysis.DiskRevision
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.language.Directive

/** Watch literal includes even in skipped branches, and mirror unsaved headers for this probe. */
internal class ProbeIncludes(private val headers: ProbeHeaders) {
    private val candidates = mutableMapOf<Path, DiskRevision?>()
    val watched: Set<Path> get() = candidates.keys
    val missingNames = mutableSetOf<String>()
    private val sources = mutableMapOf<Path, ProbeHeaders.Source>()
    private var dirty = false

    fun collect(root: Path, text: CharSequence, directives: List<Directive>, searchPaths: List<Path>): Boolean {
        val lookup = headers.Lookup()
        val pending = ArrayDeque<Pair<Path, IncludeLookups>>()
        pending.add(root to IncludeLookups.scan(text, directives))
        val documents = FileDocumentManager.getInstance()
        val unsaved by lazy(LazyThreadSafetyMode.NONE) {
            runReadActionBlocking {
                buildMap {
                    for (document in documents.unsavedDocuments) {
                        ProgressManager.checkCanceled()
                        val file = documents.getFile(document)?.takeIf { it.isInLocalFileSystem } ?: continue
                        put(file.toNioPath().normalize(), document)
                    }
                }
            }
        }
        var size = 0L
        var absoluteInclude = false
        while (pending.isNotEmpty()) {
            val (path, lookups) = pending.removeFirst()
            for ((includePath, quoted) in lookups.includes) {
                ProgressManager.checkCanceled()
                absoluteInclude = absoluteInclude || includePath.isAbsolute
                val directories = if (quoted) listOf(path.parent) + searchPaths else searchPaths
                val candidate = findHeader(root.parent, directories, includePath, lookup)
                if (watched.size >= MAX_SEARCH_CANDIDATES) return false
                if (candidate == null) {
                    // This may be an inactive include, or be created later in a new workspace search path.
                    missingNames.add(includePath.fileName.toString())
                    continue
                }
                // The stdin root and the real file would have different include identities.
                if (candidate == root) return false
                if (candidate in sources) continue
                if (sources.size + 1 >= MAX_FILES) return false
                // Watch registration rechecks the revision sampled before this walk.
                val edited = unsaved[candidate]?.let { document -> runReadActionBlocking { document.immutableCharSequence } }
                val source = ProbeHeaders.Source(checkNotNull(candidates[candidate]), edited)
                val header = headers.read(candidate, source, MAX_HEADER_BYTES - size) ?: return false
                size += header.size
                dirty = dirty || source.edited != null
                sources[candidate] = source
                pending.add(candidate to (header.lookups ?: return false))
            }
            if (!lookups.complete) return false
        }
        // Absolute includes bypass a mirror and could pick up an older on-disk buffer.
        if (dirty && absoluteInclude) return false
        if (!lookup.finish()) throw ProcessCanceledException()
        return true
    }

    private fun findHeader(workingDirectory: Path, directories: List<Path>, name: Path, lookup: ProbeHeaders.Lookup): Path? {
        // Watch missing higher-priority paths too: creating one can shadow the included file.
        for (directory in directories) {
            ProgressManager.checkCanceled()
            val candidate = workingDirectory.resolve(directory).resolve(name).normalize()
            if (candidate !in candidates) {
                candidates[candidate] = lookup.revision(candidate)
            }
            if (candidates[candidate] != null) return candidate
            if (watched.size >= MAX_SEARCH_CANDIDATES || name.isAbsolute) break
        }
        return null
    }

    fun run(compiler: Compiler, path: Path, rootText: CharSequence, probe: BranchProbe): List<TextRange> {
        fun preprocess(directory: Path, includes: List<Path>): List<TextRange> {
            val command = compiler.command(directory, includes)
                .withParameters("-E", "-warnings-disable", "15205", "--", "-")
            val trailer = probe.output()
            val output = Compiler.run(command, probe.source, 5000, onStdout = trailer::accept)
            // Some preprocessing errors still have exit code zero in Slang 2026.22.
            if (output.exitCode != 0 || output.stderr.isNotBlank()) return emptyList()
            return trailer.inactiveRanges().orEmpty()
        }
        if (!dirty) return preprocess(path.parent, compiler.searchPaths)
        val temp = FileUtil.createTempDirectory("slang-branches-", null)
        try {
            val overlay = CompilerSourceOverlay(temp.toPath())
            val revisions: Map<Path, Any> = buildMap(sources.size + 1) {
                put(path, rootText)
                putAll(sources)
            }
            overlay.update(revisions) { candidate ->
                if (candidate == path) rootText else sources.getValue(candidate).stagingText(candidate)
            }
            val searchPaths = compiler.searchPaths.map { path.parent.resolve(it).normalize() }
            return preprocess(overlay.staged(path).parent, overlay.includes(searchPaths))
        } finally {
            FileUtil.delete(temp)
        }
    }

    private companion object {
        const val MAX_FILES = 1024
        const val MAX_SEARCH_CANDIDATES = 16384
        const val MAX_HEADER_BYTES = 16L * 1024 * 1024
    }
}
