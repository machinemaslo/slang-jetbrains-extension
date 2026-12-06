package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import java.net.URI
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import slanglsp.analysis.WeightedCache
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.language.isSlangIdentifierToken
import slanglsp.server.BuiltinFiles.BuiltinFile
import slanglsp.server.protocol.DocumentUris

/** Repairs import-dependent columns. Each search owns and uses its cache serially. */
internal class DefinitionLocations(private val deduplicateWireLocations: Boolean = false) {
    private val lines = WeightedCache<Line, LineCandidates>(MAX_CACHED_LINE_BYTES)
    private val signatures = OverloadMatcher.VerifiedSignatures()
    private val empty = Candidates(emptyList())
    private var lastTarget: LocalTarget? = null
    private var lastDelimiters: Delimiters? = null

    private data class Line(val file: PsiFile, val number: Int)
    private data class Revision(val document: Document, val documentStamp: Long, val psiStamp: Long)
    private data class LocalTarget(val reported: String, val uri: String, val file: VirtualFile, val vfsRevision: Long)
    private data class Delimiters(val file: PsiFile, val revision: Revision, val matches: OverloadMatcher.DeclarationDelimiters)

    private class Candidates(val ranges: List<Range>) {
        var declarations: List<Range>? = null
    }

    private class LineCandidates(val revision: Revision) {
        private val names = mutableMapOf<String, Candidates>()
        private var namedBytes = 256L
        var indexAttempted = false
        var spans: IdentifierSpans? = null
            private set

        val bytes: Long get() = namedBytes + (spans?.bytes ?: 0)
        val hasRepeatedQueries: Boolean get() = names.size >= MIN_NAMES_TO_INDEX

        operator fun get(name: String): Candidates? = names[name]

        fun useIndex(index: IdentifierSpans) {
            spans = index
            names.clear()
            namedBytes = 256L
        }

        fun remember(name: String, candidates: Candidates) {
            // Account for the name, its ranges and the lazily computed declaration list.
            val weight = 128L + 2L * name.length + 96L * candidates.ranges.size
            if (namedBytes + weight <= MAX_NAMED_BYTES_PER_LINE) {
                names[name] = candidates
                namedBytes += weight
            }
        }
    }

    fun normalize(
        source: PsiFile,
        offset: Int,
        name: String?,
        locations: List<Location>,
        verify: Boolean = false,
    ): List<Location> {
        if (name == null || locations.isEmpty()) {
            return locations
        }

        val result = mutableListOf<Location>()
        val seen = if (deduplicateWireLocations && locations.size > 1) HashSet<Location>() else null
        var selectedSignature: Lazy<OverloadMatcher.SelectedSignature?>? = null

        for (location in locations) {
            ProgressManager.checkCanceled()
            // Location equality compares the reported URI and both ends of the reported range.
            if (seen != null && !seen.add(location)) continue

            val target = runReadActionBlocking {
                val uri = location.uri
                val revision = VirtualFileManager.getInstance().modificationCount
                val previous = lastTarget?.takeIf { it.reported == uri && it.vfsRevision == revision && it.file.isValid }
                val file = previous?.file ?: DocumentUris.findLocalFile(uri)
                if (file == null || file is BuiltinFile || file.fileType !== SlangFileType) {
                    return@runReadActionBlocking null
                }

                val psi = PsiManager.getInstance(source.project).findFile(file) ?: return@runReadActionBlocking null
                val canonical = previous?.uri ?: DocumentUris.fileUri(file).toString().also {
                    lastTarget = LocalTarget(uri, it, file, revision)
                }
                val candidates = candidates(psi, name, location.range?.start?.line, classify = true)
                val range = selectRange(candidates.ranges, location.range)
                Target(psi, canonical, range, declarations(psi, candidates))
            }

            if (target == null) {
                if ("file".equals(URI.create(location.uri).scheme, ignoreCase = true)) {
                    // An unresolved local file cannot prove that this is another declaration.
                    return mutableListOf()
                }
                result.add(location)
                continue
            }

            var range = target.range

            if (target.declarations.size > 1) {
                // Even a wrong column can land exactly on another overload.
                val selection = selectedSignature ?: lazy(LazyThreadSafetyMode.NONE) {
                    OverloadMatcher.selectedSignature(source, offset, name, verify)
                }.also { selectedSignature = it }
                range = OverloadMatcher.resolve(selection, target.file, name, target.declarations, verify, signatures)
            } else if (range == null && target.declarations.size == 1) {
                range = target.declarations.first()
            }

            if (range == null) {
                // A partial/ambiguous result cannot establish that a candidate is unrelated.
                return mutableListOf()
            }

            // LSP positions and ranges are mutable; keep the cached instances private.
            result.add(Location(target.uri, range.copyRange()))
        }

        selectedSignature?.value?.checkCurrent()
        return result
    }

    fun identifierRange(file: PsiFile, name: String, reported: Range): Range? =
        selectRange(candidates(file, name, reported.start?.line).ranges, reported)?.copyRange()

    private fun candidates(file: PsiFile, name: String, line: Int?, classify: Boolean = false): Candidates {
        if (file.language !== SlangLanguage.INSTANCE || name.isEmpty()) return empty
        val documents = PsiDocumentManager.getInstance(file.project)
        val document = documents.getDocument(file)
        if (document == null || line == null || line !in 0..<document.lineCount) {
            return empty
        }

        // While an edit is uncommitted, PSI can still describe a different version of the line.
        if (!documents.isCommitted(document)) {
            lines.removeKeysMatching { it.file === file }
            return scanName(file, document, line, name, classify)
        }

        val key = Line(file, line)
        val revision = Revision(document, document.modificationStamp, file.modificationStamp)
        val previous = lines.getCurrent(key) { it.revision == revision }
        val cached = previous ?: LineCandidates(revision)
        cached[name]?.let { return it }

        val previousBytes = cached.bytes
        // One-off lookups stay small. A line with many queries can share one scan, even if it is generated.
        if (!cached.indexAttempted && cached.hasRepeatedQueries) {
            indexLine(file, document, line)?.let(cached::useIndex)
            cached.indexAttempted = true
        }

        val spans = cached.spans
        val matches = if (spans == null) {
            findName(file, document, line, name, classify)
        } else {
            indexedName(document, line, name, spans)
        }
        // Overload classification is more expensive than an exact offset lookup.
        if (spans == null || matches.ranges.size > 1) cached.remember(name, matches)
        if (previous == null || cached.bytes != previousBytes) lines.put(key, cached, cached.bytes)
        return matches
    }

    private fun selectRange(candidates: List<Range>, reported: Range?): Range? {
        if (candidates.size <= 1) {
            return candidates.singleOrNull()
        }

        val start = reported?.start ?: return null
        val index = candidates.binarySearchBy(start.character) { it.start.character }
        return candidates.getOrNull(index)?.takeIf { it.start == start }
    }

    private fun findName(file: PsiFile, document: Document, line: Int, name: String, classify: Boolean): Candidates {
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        // Bound the work of the literal search on long generated lines and identifiers.
        if ((end - start).toLong() * name.length > MAX_LITERAL_SEARCH_WORK) {
            return scanName(file, document, line, name, classify)
        }

        val text = document.immutableCharSequence
        val offset = StringUtil.indexOf(text, name, start, end)
        if (offset < 0) return empty
        if (StringUtil.indexOf(text, name, offset + 1, end) >= 0) {
            // Dense matches are cheaper to check in one walk of the line's leaves.
            return scanName(file, document, line, name, classify)
        }

        val leaf = file.findElementAt(offset) ?: return empty
        if (!leaf.node.elementType.isSlangIdentifierToken() || leaf.textLength != name.length || leaf.textOffset != offset) {
            return empty
        }
        return Candidates(listOf(tokenRange(line, offset - start, name.length)))
    }

    private fun scanName(file: PsiFile, document: Document, line: Int, name: String, classify: Boolean): Candidates {
        val matches = ArrayList<Range>(1)
        val declarations = if (classify) ArrayList<Range>() else null
        val pairs by lazy(LazyThreadSafetyMode.NONE) { delimiters(file, document) }
        var firstMatch: PsiElement? = null
        val complete = scanLine(file, document, line) { leaf, text, start, column, length ->
            if (length == name.length && text.regionMatches(start, name, 0, length)) {
                val range = tokenRange(line, column, length)
                if (declarations != null) {
                    if (matches.isEmpty()) {
                        // Only classify once a second occurrence makes the line ambiguous.
                        firstMatch = leaf
                    } else {
                        firstMatch?.let { first ->
                            if (OverloadMatcher.isFunctionDeclaration(first, pairs)) declarations.add(matches.first())
                            firstMatch = null
                        }
                        if (OverloadMatcher.isFunctionDeclaration(leaf, pairs)) declarations.add(range)
                    }
                }
                matches.add(range)
            }
        }
        if (!complete || matches.isEmpty()) {
            return empty
        }

        return Candidates(matches).also { if (matches.size > 1) it.declarations = declarations }
    }

    private fun indexLine(file: PsiFile, document: Document, line: Int): IdentifierSpans? {
        val spans = IdentifierSpans.Builder(document.immutableCharSequence)
        val complete = scanLine(file, document, line) { _, _, start, _, length ->
            if (spans.size == MAX_INDEXED_LINE_SPANS) return null
            spans.add(start, start + length)
        }
        return if (complete) spans.build() else null
    }

    private fun indexedName(document: Document, line: Int, name: String, spans: IdentifierSpans): Candidates {
        val lineStart = document.getLineStartOffset(line)
        val matches = ArrayList<Range>(1)
        spans.forEachMatch(document.immutableCharSequence, name) { start ->
            matches.add(tokenRange(line, start - lineStart, name.length))
        }
        return if (matches.isNotEmpty()) Candidates(matches) else empty
    }

    private fun declarations(file: PsiFile, candidates: Candidates): List<Range> {
        val ranges = candidates.ranges
        if (ranges.size <= 1) return emptyList()
        candidates.declarations?.let { return it }

        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return emptyList()
        val line = ranges.first().start.line
        val delimiters = delimiters(file, document)
        return buildList {
            var next = 0
            scanLine(file, document, line) { leaf, _, _, column, _ ->
                val range = ranges[next]
                if (column == range.start.character) {
                    if (OverloadMatcher.isFunctionDeclaration(leaf, delimiters)) {
                        add(range)
                    }
                    if (++next == ranges.size) return@buildList
                }
            }
        }.also { candidates.declarations = it }
    }

    private fun delimiters(file: PsiFile, document: Document): OverloadMatcher.DeclarationDelimiters {
        val revision = Revision(document, document.modificationStamp, file.modificationStamp)
        return lastDelimiters?.takeIf { it.file === file && it.revision == revision }?.matches
            ?: OverloadMatcher.DeclarationDelimiters().also { lastDelimiters = Delimiters(file, revision, it) }
    }

    private inline fun scanLine(
        file: PsiFile,
        document: Document,
        line: Int,
        consume: (leaf: PsiElement, text: CharSequence, start: Int, column: Int, length: Int) -> Unit,
    ): Boolean {
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        if (start == end) {
            return false
        }
        val text = document.immutableCharSequence
        var leaf = file.findElementAt(start) ?: return false
        var tokenStart = leaf.textOffset
        while (tokenStart < end) {
            ProgressManager.checkCanceled()
            val length = leaf.textLength
            val tokenEnd = tokenStart + length

            if (tokenStart >= start &&
                tokenEnd <= end &&
                leaf.node.elementType.isSlangIdentifierToken()) {
                consume(leaf, text, tokenStart, tokenStart - start, length)
            }

            if (tokenEnd >= end) {
                break
            }
            leaf = PsiTreeUtil.nextLeaf(leaf) ?: return false
            tokenStart = tokenEnd
        }

        return true
    }

    private fun tokenRange(line: Int, column: Int, length: Int): Range =
        Range(Position(line, column), Position(line, column + length))

    private fun Range.copyRange(): Range =
        Range(Position(start.line, start.character), Position(end.line, end.character))

    @JvmRecord
    private data class Target(val file: PsiFile, val uri: String?, val range: Range?, val declarations: List<Range>)
}

private const val MIN_NAMES_TO_INDEX = 3
private const val MAX_INDEXED_LINE_SPANS = 32 * 1024
private const val MAX_LITERAL_SEARCH_WORK = 128L * 1024
private const val MAX_NAMED_BYTES_PER_LINE = 128L * 1024
private const val MAX_CACHED_LINE_BYTES = 2L * 1024 * 1024
