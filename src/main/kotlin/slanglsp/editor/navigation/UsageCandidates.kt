package slanglsp.editor.navigation

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.WeightedCache
import slanglsp.language.forEachCodeToken
import slanglsp.language.generics.GenericTokens
import slanglsp.language.isSlangIdentifierToken
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings

/** Candidates only: each occurrence is subsequently checked with textDocument/definition. */
internal object UsageCandidates {
    fun find(code: CharSequence, name: String): List<Int> {
        if (!code.contains(name)) {
            return emptyList()
        }
        return buildList {
            forEachCodeToken(code) { type, start, end ->
                if (type.isSlangIdentifierToken() && end - start == name.length &&
                    code.regionMatches(start, name, 0, name.length)) {
                    add(start)
                }
            }
        }
    }

    /** Retain only the offsets of pending names. */
    fun index(text: CharSequence, names: Set<String>, tokens: GenericTokens? = null): Map<String, List<Int>> {
        if (tokens == null && names.size == 1) {
            val name = names.first()
            val offsets = find(text, name)
            return if (offsets.isEmpty()) emptyMap() else mapOf(name to offsets)
        }
        val shortest = names.minOfOrNull(String::length) ?: return emptyMap()
        val longest = names.maxOf(String::length)
        val offsets = mutableMapOf<String, MutableList<Int>>()
        fun record(token: String, start: Int) {
            if (token in names) {
                offsets.getOrPut(token, ::mutableListOf).add(start)
            }
        }
        if (tokens == null) {
            forEachCodeToken(text) { type, start, end ->
                if (type.isSlangIdentifierToken() && end - start in shortest..longest) {
                    record(text.subSequence(start, end).toString(), start)
                }
            }
        } else {
            for (index in tokens.indices) {
                ProgressManager.checkCanceled()
                if (tokens.type(index)?.isSlangIdentifierToken() != true) continue

                record(tokens.word(index), tokens.start(index))
            }
        }
        return offsets
    }

    /** Reuse small repeated queries, and index all identifiers only where the queried names vary. */
    class Observations {
        private class Revision(document: Document, val stamp: Long) {
            val document = WeakReference(document)

            fun matches(document: Document, stamp: Long): Boolean =
                this.stamp == stamp && this.document.get() === document
        }

        private class Buffer(
            val revision: Revision,
            val names: Set<String>,
            val offsets: Map<String, List<Int>>? = null,
        ) {
            fun matching(requested: Set<String>): Map<String, List<Int>>? {
                val matches = offsets ?: return null
                if (!names.containsAll(requested)) return null
                return if (names.size == requested.size) matches else matches.filterKeys { it in requested }
            }
        }

        private class Indexed(val revision: Revision, val identifiers: IdentifierSpans? = null)

        // A sweep that needs full indexes must not evict the smaller focused results.
        private val files = WeightedCache<VirtualFile, Buffer>(MAX_FOCUSED_BYTES, MAX_OBSERVED_FILES)
        private val indexes = WeightedCache<VirtualFile, Indexed>(MAX_INDEX_BYTES, MAX_OBSERVED_FILES)

        fun index(
            file: VirtualFile,
            document: Document,
            stamp: Long,
            text: CharSequence,
            names: Set<String>,
        ): Map<String, List<Int>> {
            if (!file.isInLocalFileSystem || text.length > MAX_OBSERVED_TEXT_LENGTH || names.isEmpty()) {
                return index(text, names)
            }

            fun observed() = files[file]?.takeIf { it.revision.matches(document, stamp) }
            fun indexed() = indexes[file]?.takeIf { it.revision.matches(document, stamp) }

            val previous = observed()
            previous?.matching(names)?.let { return it }
            val previousIndex = indexed()
            previousIndex?.identifiers?.let { return it.matching(text, names) }

            val revision = previous?.revision ?: previousIndex?.revision
            if (revision == null) {
                val matches = index(text, names)
                synchronized(files) {
                    if (document.modificationStamp == stamp && observed() == null && indexed() == null) {
                        val current = Revision(document, stamp)
                        if (names.size <= MAX_FOCUSED_NAMES && observationBytes(names) <= MAX_FOCUSED_ENTRY_BYTES) {
                            indexes.remove(file)
                            files.put(file, Buffer(current, java.util.Set.copyOf(names)), observationBytes(names))
                        } else {
                            // Keep broad admission markers with the indexes they can become.
                            files.remove(file)
                            indexes.put(file, Indexed(current), OBSERVATION_ENTRY_BYTES)
                        }
                    }
                }
                return matches
            }

            return synchronized(revision) {
                val current = observed()
                current?.matching(names)?.let { return@synchronized it }
                indexed()?.identifiers?.let { return@synchronized it.matching(text, names) }
                if (current != null && current.names.containsAll(names)) {
                    val matches = index(text, names)
                    val bytes = observationBytes(names) + matches.values.sumOf { 64L + 24L * it.size }
                    if (bytes <= MAX_FOCUSED_ENTRY_BYTES) {
                        val offsets = buildMap(matches.size) {
                            for ((name, positions) in matches) {
                                put(name, java.util.List.copyOf(positions))
                            }
                        }
                        synchronized(files) {
                            if (document.modificationStamp == stamp && observed() === current) {
                                files.put(file, Buffer(current.revision, java.util.Set.copyOf(names), offsets), bytes)
                            }
                        }
                        return@synchronized offsets
                    }
                    return@synchronized matches
                }

                val spans = IdentifierSpans.Builder(text)
                forEachCodeToken(text) { type, start, end ->
                    if (type.isSlangIdentifierToken()) spans.add(start, end)
                }
                val identifiers = spans.build()
                synchronized(files) {
                    if (document.modificationStamp == stamp &&
                        (observed()?.revision === revision || indexed()?.revision === revision)) {
                        indexes.put(file, Indexed(revision, identifiers), identifiers.bytes + OBSERVATION_ENTRY_BYTES)
                    }
                }
                identifiers.matching(text, names)
            }
        }

        private fun observationBytes(names: Set<String>): Long =
            OBSERVATION_ENTRY_BYTES + names.sumOf { 64L + 2L * it.length }
    }

    private fun IdentifierSpans.matching(text: CharSequence, names: Set<String>): Map<String, List<Int>> {
        val matches = mutableMapOf<String, List<Int>>()
        for (name in names) {
            ProgressManager.checkCanceled()
            val offsets = buildList {
                forEachMatch(text, name) { add(it) }
            }
            if (offsets.isNotEmpty()) matches[name] = offsets
        }
        if (matches.size < 2) return matches

        // Keep the same first-occurrence order as the direct scan for windowed verification.
        return matches.entries.sortedBy { it.value.first() }.associateTo(linkedMapOf()) { it.key to it.value }
    }
}

/** Shares candidate lookups across editor and batch analysis of the same project. */
@Service(Service.Level.PROJECT)
internal class ProjectUsageCandidates(private val project: Project) : Disposable {
    data class Revision(val sources: ProjectSlangChanges.Revision, val server: Long, val settings: Long)

    private val sources = project.service<ProjectSlangChanges>()
    val postings = IndexedSourceFiles.WordPostings()
    val occurrences = UsageCandidates.Observations()
    private val settings = AtomicLong()

    init {
        ProjectSettings.getInstance(project).onChange(this) { settings.incrementAndGet() }
    }

    fun revision(): Revision =
        Revision(sources.projectRevision(), ServerSettings.analysisGeneration(project), settings.get())

    override fun dispose() = Unit
}

private const val MAX_OBSERVED_TEXT_LENGTH = 128 * 1024
private const val MAX_FOCUSED_BYTES = 512L * 1024
private const val MAX_INDEX_BYTES = 4L * 1024 * 1024 - MAX_FOCUSED_BYTES
private const val MAX_OBSERVED_FILES = 512
private const val MAX_FOCUSED_NAMES = 16
private const val MAX_FOCUSED_ENTRY_BYTES = 16L * 1024
private const val OBSERVATION_ENTRY_BYTES = 256L
