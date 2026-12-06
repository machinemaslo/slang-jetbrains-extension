package slanglsp.editor.inspections.diagnostics

import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.HexFormat
import slanglsp.analysis.DirectoryMisses
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.isEmptyDirectory
import slanglsp.analysis.sha256
import slanglsp.analysis.utf8Sha256
import slanglsp.compiler.CompilerLookups
import slanglsp.compiler.isLiterateSlangSource
import slanglsp.compiler.isSerializedSlangModule

/** Keeps equality across discovery revisions without hashing module-wide collections for each file. */
internal class Hashed<T : Any>(val value: T) {
    private val hash = value.hashCode()

    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean =
        this === other || other is Hashed<*> && hash == other.hash && value == other.value
}

/** A weakly interned set of names, shared by watches and logical reply keys. */
internal class MissingNameSet(names: Set<Path>) : AbstractSet<Path>() {
    private val entries = java.util.Set.copyOf(names)
    private val hash = entries.hashCode()
    val weight by lazy { WeightedCache.SharedWeight(64L + missingNameBytes(entries)) }

    override val size: Int get() = entries.size

    override fun iterator(): Iterator<Path> = entries.iterator()

    override fun contains(element: Path): Boolean = element in entries

    override fun equals(other: Any?): Boolean =
        entries == if (other is MissingNameSet) other.entries else other

    override fun hashCode(): Int = hash
}

/** A conservative inventory of the disk paths a diagnostic command can read. */
internal class DiagnosticInputs private constructor(
    val disk: DiskSnapshot,
    val sourceDigests: Hashed<Map<Path, String>>,
    private val searchOrder: List<Path>,
    private val competingDirectories: List<Set<Path>>?,
) {
    private val searchDirectories by lazy { searchOrder.toSet() }

    val sharedMissWeights: Set<WeightedCache.SharedWeight> get() = disk.key.value.sharedMissWeights

    // Include both the original directory observation and its refreshed validation hint.
    val exclusiveBytes: Long get() = disk.key.value.exclusiveBytes + 256L * disk.misses.size +
        sourceDigests.value.keys.sumOf { 192L + 2L * it.toString().length } +
        searchOrder.sumOf { 128L + 2L * it.toString().length } +
        competingDirectories.orEmpty().sumOf { 64L + 48L * it.size }

    fun isCurrent(): Boolean = disk.isCurrent()

    /**
     * The overlay and its corresponding disk directory move together. Every search in the
     * captured graph must still select its original winner; the order of the losers is irrelevant.
     */
    fun accepts(order: List<Path>): Boolean {
        if (order == searchOrder) return true
        val competitions = competingDirectories ?: return false
        if (competitions.isEmpty()) return order.toSet() == searchDirectories

        val ranks = HashMap.newHashMap<Path, Int>(order.size)
        for ((rank, directory) in order.withIndex()) {
            ProgressManager.checkCanceled()
            ranks.putIfAbsent(directory, rank)
        }
        if (ranks.keys != searchDirectories) return false

        for (paths in competitions) {
            ProgressManager.checkCanceled()
            val contenders = paths.iterator()
            val winnerRank = ranks.getValue(contenders.next())
            while (contenders.hasNext()) {
                if (ranks.getValue(contenders.next()) < winnerRank) return false
            }
        }
        return true
    }

    data class FileRevision(val realPath: Path, val version: DiskRevision) {
        val size: Long get() = version.size

        fun contentDigest(path: Path, sizeLimit: Int): String? =
            if (size <= sizeLimit) available { fingerprint(readBytes(path)) } else null

        fun readBytes(path: Path): ByteArray {
            val bytes = version.readBytes(path, followLinks = true)
            if (path.toRealPath() != realPath) {
                throw IOException("Compiler input changed while reading: $path")
            }
            return bytes
        }

        companion object {
            /** A directory or an absent path cannot satisfy a file lookup. */
            fun read(path: Path, likelyMissing: Boolean = false): FileRevision? {
                val revision = DiskRevision.read(path, followLinks = true, likelyMissing = likelyMissing) ?: return null
                if (revision.directory) return null
                if (!revision.regularFile) throw IOException("Untracked compiler path: $path")

                return FileRevision(path.toRealPath(), revision)
            }
        }
    }

    data class DiskFile(val revision: FileRevision, val digest: String)

    /** The result depends on lookup outcomes. Directory times only accelerate checking the misses. */
    data class DiskKey(
        val directory: Path,
        val realDirectory: Path,
        val files: Map<Path, DiskFile?>,
        val misses: Map<Path, Set<Path>>,
    ) {
        val sharedMissWeights: Set<WeightedCache.SharedWeight> by lazy {
            misses.values.mapNotNullTo(hashSetOf()) { (it as? MissingNameSet)?.weight }
        }

        val exclusiveBytes: Long by lazy {
            files.entries.sumOf { (path, file) ->
                256L + 2L * (path.toString().length + (file?.revision?.realPath?.toString()?.length ?: 0))
            } + misses.entries.sumOf { (directory, names) ->
                val nameBytes = if (names is MissingNameSet) 0L else missingNameBytes(names)
                128L + 2L * directory.toString().length + nameBytes
            }
        }
    }

    class DiskSnapshot(
        private val directory: Path,
        private val realDirectory: Path,
        private val files: Map<Path, DiskFile?>,
        val misses: Set<DirectoryMisses>,
    ) {
        val key by lazy { Hashed(DiskKey(directory, realDirectory, files, misses.associate { it.path to it.names })) }

        fun isCurrent(): Boolean = available {
            Files.isDirectory(directory) && directory.toRealPath() == realDirectory &&
                misses.all { observation ->
                    ProgressManager.checkCanceled()
                    observation.isCurrent()
                } && files.all { (path, file) ->
                    ProgressManager.checkCanceled()
                    val revision = FileRevision.read(path, likelyMissing = file == null)
                    revision == file?.revision && (file == null || file.revision.version.canReuseBytes ||
                        fingerprint(file.revision.readBytes(path)) == file.digest)
                }
        } == true
    }

    /** Facts of an immutable overlay, independent of which disk files the compiler can see. */
    class StagedSources(val texts: Map<Path, String>) {
        private val lookups = mutableMapOf<Path, CompilerLookups?>()
        private var lookupBytes = 0L
        val digests by lazy { digestSources(texts, staged = true) }

        @Synchronized
        fun lookups(path: Path): CompilerLookups? {
            if (path in lookups) return lookups[path]

            val facts = CompilerLookups.scan(texts.getValue(path), MAX_SOURCE_BYTES)
            val bytes = 128L + (facts?.retainedBytes ?: 0L)
            if (bytes <= MAX_STAGED_LOOKUP_BYTES - lookupBytes) {
                lookups[path] = facts
                lookupBytes += bytes
            }
            return facts
        }
    }

    private class Scanner(
        private val staged: Set<Path>,
        private val includes: List<Path>,
        private val stagedSources: StagedSources?,
    ) {
        private class Parent(val revision: DiskRevision?, val cannotContainFiles: Boolean) {
            var watched = false
            val missingNames = linkedSetOf<Path>()
        }

        private data class Source(val path: Path, val staged: Boolean, val text: String)
        private data class Match(val path: Path, val diskRevision: DiskRevision?)
        private data class Search(val winner: Match?, val matches: Set<Path>)

        val disk = linkedMapOf<Path, DiskFile?>()
        val competingDirectories: List<Set<Path>>
            get() = searches.values.mapNotNull { it.matches.takeIf { matches -> matches.size > 1 } }

        private val searches = linkedMapOf<Path, Search>()
        private val entries = mutableMapOf<Path, DiskRevision?>()
        private val parents = linkedMapOf<Path, Parent>()
        private val pending = ArrayDeque<Source>()
        private val macros = hashSetOf<String>()
        private val moduleIdentifiers = hashSetOf<String>()
        private var remaining = MAX_SOURCE_BYTES
        private var diskFiles = 0
        private var checks = 0

        fun directoryMisses(watch: (Path, DiskRevision?, Set<Path>) -> DirectoryMisses): Set<DirectoryMisses> =
            parents.mapNotNullTo(linkedSetOf()) { (path, parent) ->
                if (parent.watched) watch(path, parent.revision, parent.missingNames) else null
            }

        fun collect(sources: Map<Path, String>, definitions: List<String>): Boolean {
            if (sources.size > MAX_FILES) return false
            for (definition in definitions) {
                if (!consume(definition.length)) return false
                macros.add(CompilerLookups.macroIdentifier(definition) ?: return false)
            }
            for ((path, text) in sources) {
                if (!consume(text.length)) return false
                pending.addLast(Source(path, path in staged, text))
            }
            while (pending.isNotEmpty()) {
                ProgressManager.checkCanceled()
                if (!collect(pending.removeFirst())) return false
            }
            return moduleIdentifiers.none { it in macros }
        }

        private fun collect(source: Source): Boolean {
            if (source.path.isLiterateSlangSource()) return false
            val facts = if (source.staged && stagedSources != null) {
                stagedSources.lookups(source.path)
            } else {
                CompilerLookups.scan(source.text, MAX_SOURCE_BYTES)
            } ?: return false
            macros.addAll(facts.macros)
            for ((path, quoted) in facts.includes) {
                lookup(source, path, quoted)
            }
            for ((paths, identifiers) in facts.modules) {
                var found = false
                // A failed module load can fall through to another spelling or to source.
                for (name in paths) {
                    if (lookup(source, name, quoted = true)) found = true
                }
                if (!found && paths.any(Path::isSerializedSlangModule)) {
                    // Slang can fall back to SDK standard modules, whose inputs aren't in these search paths.
                    return false
                }
                moduleIdentifiers.addAll(identifiers)
            }
            return true
        }

        private fun lookup(source: Source, requested: Path, quoted: Boolean): Boolean {
            if (requested.any { it.toString() == ".." }) throw IOException(requested.toString())
            if (requested.isAbsolute) {
                val path = requested.normalize()
                checkLookupBudget(path)
                return select(diskMatch(path))
            }
            if (requested.root != null) throw IOException(requested.toString())

            // Stdin's quoted lookups start in the working directory (the input's parent).
            // For a staged source the adjacent directory is also staged, even if the disk
            // directory contains other files. System includes only search the -I paths.
            if (quoted) {
                val path = source.path.parent.resolve(requested).normalize()
                checkLookupBudget(path)
                val adjacent = if (source.staged) stagedMatch(path) else diskMatch(path)
                if (select(adjacent)) return true
            }
            val search = searches.getOrPut(requested) {
                var winner: Match? = null
                val matches = linkedSetOf<Path>()
                for (directory in includes) {
                    val path = directory.resolve(requested).normalize()
                    checkLookupBudget(path)
                    val match = stagedMatch(path) ?: searchDisk(directory, path) ?: continue
                    if (winner == null) winner = match
                    matches.add(directory)
                    // Standalone retries always use the same search order.
                    if (staged.isEmpty()) break
                }
                Search(winner, matches)
            }
            return select(search.winner)
        }

        private fun stagedMatch(path: Path): Match? = if (path in staged) Match(path, null) else null

        private fun searchDisk(directory: Path, path: Path): Match? {
            // A whole empty or missing search root covers all its nested candidate paths.
            val info = parents.getOrPut(directory) { inspectDirectory(directory) }
            if (info.cannotContainFiles) {
                info.watched = true
                return null
            }
            return diskMatch(path)
        }

        private fun diskMatch(path: Path): Match? {
            val parent = path.parent
            val name = path.fileName
            val info = parent?.let { parents.getOrPut(it) { inspectDirectory(it) } }
            if (info?.cannotContainFiles == true) {
                info.watched = true
                return null
            }
            if (name != null && info != null && name in info.missingNames) return null

            if (path !in entries) {
                // Only absent directory entries can be covered by their parent's revision. A
                // dangling symlink can gain a target without changing the directory that holds it.
                val entry = DiskRevision.read(path, followLinks = false, likelyMissing = true)
                if (entry == null && info != null && name != null) {
                    info.watched = true
                    info.missingNames.add(name)
                    return null
                }
                val version = if (entry?.kind == DiskRevision.Kind.OTHER) {
                    DiskRevision.read(path, followLinks = true, likelyMissing = true)
                } else {
                    entry
                }
                if (version?.kind == DiskRevision.Kind.OTHER || entries.size >= MAX_CANDIDATES) throw IOException(path.toString())
                entries[path] = version?.takeIf(DiskRevision::regularFile)
                if (entries[path] == null) disk[path] = null
            }
            return entries[path]?.let { Match(path, it) }
        }

        private fun select(match: Match?): Boolean {
            if (match == null) return false
            val version = match.diskRevision ?: return true
            val path = match.path
            if (disk[path] != null) return true
            if (path.isSerializedSlangModule() || version.size > remaining || diskFiles == MAX_FILES) {
                throw IOException(path.toString())
            }
            val revision = FileRevision(path.toRealPath(), version)
            // A symlink can make Slang reuse a source loaded under another directory's name.
            if (revision.realPath != path) throw IOException(path.toString())

            diskFiles++
            remaining -= revision.size.toInt()
            val bytes = revision.readBytes(path)
            disk[path] = DiskFile(revision, fingerprint(bytes))
            pending.addLast(Source(path, staged = false, bytes.decodeToString(throwOnInvalidSequence = true)))
            return true
        }

        private fun checkLookupBudget(path: Path) {
            ProgressManager.checkCanceled()
            if (++checks > MAX_LOOKUP_CHECKS) throw IOException(path.toString())
        }

        private fun inspectDirectory(path: Path): Parent {
            if (parents.size >= MAX_CANDIDATES) throw IOException(path.toString())

            val revision = DiskRevision.read(path, followLinks = true, likelyMissing = true)
            return Parent(revision, revision?.directory != true || isEmptyDirectory(path))
        }

        private fun consume(size: Int): Boolean {
            if (size > remaining) return false
            remaining -= size
            return true
        }
    }

    companion object {
        fun capture(
            sources: StagedSources,
            directory: Path,
            includes: List<Path>,
            macros: List<String>,
            watch: (Path, DiskRevision?, Set<Path>) -> DirectoryMisses = ::DirectoryMisses,
        ): DiagnosticInputs? = capture(sources.texts, true, directory, includes, macros, null, watch, sources)

        fun capture(
            sources: Map<Path, String>,
            staged: Boolean,
            directory: Path,
            includes: List<Path>,
            macros: List<String>,
            sourceDigests: Map<Path, String>? = null,
            watch: (Path, DiskRevision?, Set<Path>) -> DirectoryMisses = ::DirectoryMisses,
        ): DiagnosticInputs? = capture(sources, staged, directory, includes, macros, sourceDigests, watch, null)

        private fun capture(
            sources: Map<Path, String>,
            staged: Boolean,
            directory: Path,
            includes: List<Path>,
            macros: List<String>,
            sourceDigests: Map<Path, String>?,
            watch: (Path, DiskRevision?, Set<Path>) -> DirectoryMisses,
            stagedSources: StagedSources?,
        ): DiagnosticInputs? = available {
            if (includes.size > MAX_CANDIDATES || !Files.isDirectory(directory)) return@available null
            if (includes.any { !it.isAbsolute || it.normalize() != it }) return@available null
            val searchOrder = includes.distinct()
            val scanner = Scanner(if (staged) sources.keys else emptySet(), searchOrder, stagedSources)
            if (!scanner.collect(sources, macros)) return@available null
            val digests = when {
                stagedSources != null -> stagedSources.digests
                sourceDigests != null -> Hashed(sourceDigests)
                else -> digestSources(sources, staged)
            } ?: return@available null
            val disk = DiskSnapshot(directory, directory.toRealPath(), scanner.disk, scanner.directoryMisses(watch))
            DiagnosticInputs(disk, digests, searchOrder, if (staged) scanner.competingDirectories else null)
        }

        private fun digestSources(sources: Map<Path, String>, staged: Boolean): Hashed<Map<Path, String>>? {
            // Opening a document can replace its stamp without changing the bytes passed to slangc.
            val digests = sources.mapValues { (_, text) ->
                ProgressManager.checkCanceled()
                sourceDigest(text, staged) ?: return null
            }
            return Hashed(digests)
        }

        fun sourceDigest(text: String, staged: Boolean = false): String? {
            if (text.length > MAX_SOURCE_BYTES) return null

            return try {
                HexFormat.of().formatHex(utf8Sha256(text, rejectMalformed = staged))
            } catch (_: CharacterCodingException) {
                null
            }
        }
    }
}

private inline fun <T> available(block: () -> T): T? = try {
    block()
} catch (_: IOException) {
    null
} catch (_: DirectoryIteratorException) {
    null
} catch (_: InvalidPathException) {
    null
} catch (_: SecurityException) {
    null
}

private fun fingerprint(bytes: ByteArray): String = HexFormat.of().formatHex(sha256(bytes))

private fun missingNameBytes(names: Set<Path>): Long = names.sumOf { 96L + 2L * it.toString().length }

private const val MAX_FILES = 128
private const val MAX_CANDIDATES = 4096
private const val MAX_LOOKUP_CHECKS = 64 * 1024
private const val MAX_SOURCE_BYTES = 2 * 1024 * 1024
private const val MAX_STAGED_LOOKUP_BYTES = 256L * 1024
