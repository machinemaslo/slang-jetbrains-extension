package slanglsp.analysis

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import slanglsp.compiler.CompilerLookups
import slanglsp.compiler.normalizedCompilerText
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.literalInclude

internal data class IncludeCandidates(
    val paths: Set<Path>,
    val externalPaths: Set<Path> = emptySet(),
    val hasExternalHeader: Boolean = false,
)

/**
 * Prove that quoted includes resolve in the including file's directory. Imports can reuse a
 * module previously loaded elsewhere by slangd; those still need workspace-wide invalidation.
 */
internal fun projectIncludes(
    file: VirtualFile,
    text: CharSequence,
    projectFiles: ProjectFileIndex,
): Set<Path>? {
    val documents = FileDocumentManager.getInstance()
    val pending = ArrayDeque<Pair<VirtualFile, CharSequence>>()
    val seen = hashSetOf(file)
    var remaining = MAX_INCLUDE_CHARS
    pending.add(file to text)
    while (pending.isNotEmpty()) {
        ProgressManager.checkCanceled()
        val (source, contents) = pending.removeFirst()
        if (!source.isValid || !projectFiles.isInContent(source) || source.canonicalPath != source.path) return null
        if (contents.length > remaining) return null

        remaining -= contents.length
        if (CompilerLookups.hasNoFileLookups(contents, MAX_INCLUDE_CHARS)) continue

        val normalized = contents.normalizedCompilerText()
        val lookups = CompilerLookups.scan(normalized, MAX_INCLUDE_CHARS) ?: return null
        if (lookups.modules.isNotEmpty() || ambiguousLookup.containsMatchIn(normalized)) return null

        val directives = PreprocessorDirectives.scan(normalized).completeDirectives ?: return null
        for (directive in directives) {
            val operand = normalized.subSequence(directive.operand, directive.end).trim()
            when (directive.name) {
                "include", "if", "ifdef", "ifndef", "elif", "else", "endif" -> Unit
                "pragma" -> if (!"once".contentEquals(operand)) return null
                "define" -> if (!numericMacro.matches(operand)) return null
                else -> return null
            }
        }
        for ((path, quoted) in lookups.includes) {
            // A present, ordinary sibling is searched first for a quoted include.
            if (!quoted || !localHeaderName.matches(path.toString())) return null
            val sibling = source.parent?.findChild(path.toString())?.takeIf { !it.isDirectory && it.name == path.toString() }
                ?: return null
            if (!seen.add(sibling)) continue
            if (seen.size > MAX_INCLUDE_FILES || sibling.length > remaining.toLong() * 4) return null

            val document = documents.getDocument(sibling) ?: return null
            pending.add(sibling to document.immutableCharSequence)
        }
    }
    seen.remove(file)
    return seen.mapTo(linkedSetOf(), VirtualFile::toNioPath)
}

/** Track possible literal include targets. slangd still decides which search path wins. */
internal fun literalIncludeCandidates(
    file: VirtualFile,
    text: CharSequence,
    projectFiles: ProjectFileIndex,
    searchDirectories: () -> List<Path>,
): IncludeCandidates {
    val vfs = LocalFileSystem.getInstance()
    val documents = FileDocumentManager.getInstance()
    val pending = ArrayDeque<Pair<VirtualFile, CharSequence>>()
    val root = file.toNioPath()
    val visited = hashSetOf(root)
    val paths = linkedSetOf<Path>()
    val externalPaths = linkedSetOf<Path>()
    var hasExternalHeader = false
    var remaining = MAX_INCLUDE_CHARS
    var searches = 0
    pending.add(file to text)
    while (pending.isNotEmpty()) {
        ProgressManager.checkCanceled()
        val (source, contents) = pending.removeFirst()
        if (contents.length > remaining) break
        remaining -= contents.length
        if (CompilerLookups.hasNoFileLookups(contents, MAX_INCLUDE_CHARS)) continue

        val normalized = contents.normalizedCompilerText()
        val directives = PreprocessorDirectives.scan(normalized).completeDirectives ?: continue
        val directory = source.toNioPath().parent ?: continue
        for (directive in directives) {
            if (directive.name != "include") continue
            val include = literalInclude(normalized.subSequence(directive.operand, directive.end), allowPreprocessing = true)
                ?: continue
            val sibling = directory.resolve(include.path).normalize()
            val candidates = sequence {
                if (include.path.isAbsolute || include.quoted) yield(sibling)
                if (!include.path.isAbsolute) {
                    yieldAll(searchDirectories().asSequence().map { it.resolve(include.path).normalize() })
                }
            }.distinct()
            for (path in candidates) {
                ProgressManager.checkCanceled()
                if (++searches > MAX_INCLUDE_SEARCHES) return IncludeCandidates(paths, externalPaths, hasExternalHeader)
                val header = vfs.findFileByNioFile(path)?.takeUnless(VirtualFile::isDirectory)
                if (path != root && paths.add(path)) {
                    val canonical = header?.canonicalFile
                    canonical?.toNioPath()?.takeUnless { it == root }?.let(paths::add)
                    val location = header ?: generateSequence(path.parent) { it.parent }
                        .firstNotNullOfOrNull(vfs::findFileByNioFile)
                    if (location == null || !projectFiles.isInContent(location) ||
                        canonical != null && !projectFiles.isInContent(canonical)
                    ) {
                        externalPaths.add(path)
                        canonical?.let { externalPaths.add(it.toNioPath()) }
                        hasExternalHeader = hasExternalHeader || header != null
                    }
                }
                if (header != null && visited.size < MAX_INCLUDE_FILES && visited.add(path) &&
                    header.length <= remaining.toLong() * 4
                ) {
                    documents.getDocument(header)?.let { pending.add(header to it.immutableCharSequence) }
                }
                if (header != null && include.quoted && path == sibling) break
            }
        }
    }
    return IncludeCandidates(paths, externalPaths, hasExternalHeader)
}

private val localHeaderName = Regex("""[A-Za-z0-9_][A-Za-z0-9_.-]*\.slangh?""")
private val numericMacro = Regex("""[A-Za-z_][A-Za-z_0-9]*[ \t]+[0-9]+""")
private val ambiguousLookup = Regex("""__file_decl|implementing|%:|\?\?|##""")
private const val MAX_INCLUDE_FILES = 32
private const val MAX_INCLUDE_CHARS = 128 * 1024
private const val MAX_INCLUDE_SEARCHES = 1_024
