package slanglsp.highlighting.branches

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.io.FileUtil
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.language.Directive
import slanglsp.language.PreprocessorDirectives

/** Watch literal includes even in skipped branches, and mirror unsaved headers when necessary. */
internal class ProbeIncludes {
    val watched = mutableSetOf<Path>()
    val missingNames = mutableSetOf<String>()
    private val sources = mutableMapOf<Path, String>()
    private var dirty = false
    private var absoluteInclude = false

    fun collect(root: Path, text: String, directives: List<Directive>, searchPaths: List<Path>): Boolean {
        val pending = ArrayDeque<Pair<Path, List<Directive>>>()
        sources[root] = text
        pending.add(root to directives)
        val documents = FileDocumentManager.getInstance()
        val unsaved = runReadActionBlocking {
            documents.unsavedDocuments.mapNotNull { document ->
                val file = documents.getFile(document)?.takeIf { it.isInLocalFileSystem }
                file?.toNioPath()?.normalize()?.let { it to document.immutableCharSequence }
            }.toMap()
        }
        var size = 0L
        while (pending.isNotEmpty()) {
            val (path, lines) = pending.removeFirst()
            for (line in lines) {
                if (line.name != "include") continue
                ProgressManager.checkCanceled()
                val operand = sources.getValue(path).substring(line.operand, line.end).replace("\\\n", "")
                val name = INCLUDE.find(operand) ?: return false
                val quoted = name.groups[1] != null
                val filename = if (quoted) name.groupValues[1] else name.groupValues[2].filterNot(Char::isWhitespace)
                if (!quoted && ("/*" in filename || "//" in filename)) return false
                val relative = Path.of(filename.replace('\\', '/'))
                absoluteInclude = absoluteInclude || relative.isAbsolute
                val directories = if (quoted) listOf(path.parent) + searchPaths else searchPaths
                val candidate = findHeader(root.parent, directories, relative)
                if (watched.size >= MAX_SEARCH_CANDIDATES) return false
                if (candidate == null) {
                    // This may be an inactive include, or be created later in a new workspace search path.
                    missingNames.add(relative.fileName.toString())
                    continue
                }
                // The stdin root and the real file would have different include identities.
                if (candidate == root) return false
                if (candidate in sources) continue
                val edited = unsaved[candidate]
                size += edited?.length?.toLong() ?: Files.size(candidate)
                if (size > MAX_HEADER_BYTES || sources.size >= MAX_FILES) return false
                val header = (edited?.toString() ?: Files.readString(candidate)).removePrefix("\uFEFF")
                    .replace("\r\n", "\n").replace('\r', '\n')
                dirty = dirty || edited != null
                sources[candidate] = header
                pending.add(candidate to (PreprocessorDirectives.scan(header) ?: return false))
            }
        }
        // Absolute includes bypass a mirror and could pick up an older on-disk buffer.
        return !dirty || !absoluteInclude
    }

    private fun findHeader(workingDirectory: Path, directories: List<Path>, name: Path): Path? {
        // Watch missing higher-priority paths too: creating one can shadow the included file.
        for (directory in directories) {
            ProgressManager.checkCanceled()
            val candidate = workingDirectory.resolve(directory).resolve(name).normalize()
            watched.add(candidate)
            if (Files.isRegularFile(candidate)) return candidate
            if (watched.size >= MAX_SEARCH_CANDIDATES || name.isAbsolute) break
        }
        return null
    }

    fun run(compiler: Compiler, path: Path, probe: BranchProbe): List<TextRange> {
        fun preprocess(directory: Path, includes: List<Path>): List<TextRange> {
            val command = compiler.command(directory, includes)
                .withParameters("-E", "-warnings-disable", "15205", "--", "-")
            val output = Compiler.run(command, probe.source, 5000)
            // Some preprocessing errors still have exit code zero in Slang 2026.22.
            if (output.exitCode != 0 || output.stderr.isNotBlank()) return emptyList()
            return probe.inactiveRanges(output.stdout).orEmpty()
        }
        if (!dirty) return preprocess(path.parent, compiler.searchPaths)
        val temp = FileUtil.createTempDirectory("slang-branches-", null)
        try {
            val overlay = CompilerSourceOverlay(temp.toPath(), sources)
            val searchPaths = compiler.searchPaths.map { path.parent.resolve(it).normalize() }
            return preprocess(overlay.staged(path).parent, overlay.includes(searchPaths))
        } finally {
            FileUtil.delete(temp)
        }
    }

    private companion object {
        val INCLUDE = Regex("""^(?:\s|/\*[\s\S]*?\*/)*+(?:"([^"]+)"|<([^>]+)>)""")
        const val MAX_FILES = 1024
        const val MAX_SEARCH_CANDIDATES = 16384
        const val MAX_HEADER_BYTES = 16L * 1024 * 1024
    }
}
