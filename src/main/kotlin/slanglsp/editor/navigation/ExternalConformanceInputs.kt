package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.containers.Interner
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.IdentityHashMap
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import slanglsp.analysis.DirectoryMisses
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.isEmptyDirectory
import slanglsp.compiler.CompilerLookups
import slanglsp.compiler.isLiterateSlangSource
import slanglsp.compiler.isSerializedSlangModule
import slanglsp.language.IncludeOperand

/** Revalidates compiler inputs and lookup candidates which could shadow them. */
internal class ExternalConformanceInputs private constructor(
    private val facts: Set<Fact>,
) {
    val pathCount: Int get() = facts.sumOf(Fact::pathCount)
    val hasReliableFileRevisions: Boolean get() = facts.none { it is Watch && !it.revision.canReuseBytes }

    fun isCurrent(requireSameDirectories: Boolean = false): Boolean =
        this === NONE || Check(requireSameDirectories).current(this)

    fun withSelectedFiles(inputs: Collection<ExternalConformanceInputs>): ExternalConformanceInputs {
        val selected = buildSet {
            addAll(facts)
            for (input in inputs) input.facts.filterIsInstanceTo<SelectedFile, _>(this)
        }
        return if (selected == facts) this else ExternalConformanceInputs(selected)
    }

    /** Invert the watches so each distinct fact is checked once and invalidates only its owners. */
    class Index private constructor(
        private val limit: Int,
        private val owners: PersistentMap<Fact, PersistentSet<Path>>,
        private val paths: Int,
        private val subscriptions: Int,
    ) {
        constructor(limit: Int) : this(limit, persistentHashMapOf(), 0, 0)

        fun contains(path: Path): Boolean = SelectedFile(path) in owners

        fun invalid(check: Check, stagedChanges: StagedChanges? = null): Set<Path> = buildSet {
            for ((fact, groups) in owners) {
                if (!check.current(fact) || stagedChanges?.affects(fact) == true) addAll(groups)
            }
        }

        fun replace(
            group: Path,
            before: Collection<ExternalConformanceInputs>,
            after: Collection<ExternalConformanceInputs>,
        ): Index? {
            val previous = factsOf(before)
            val next = factsOf(after)
            if (previous == next) return this

            var pathCount = paths
            var references = subscriptions
            val updated = owners.builder()
            for (fact in previous) {
                ProgressManager.checkCanceled()
                if (fact in next) continue

                val remaining = updated.getValue(fact).removing(group)
                if (remaining.isEmpty()) {
                    updated.remove(fact)
                    pathCount -= fact.pathCount
                } else {
                    updated[fact] = remaining
                }
                references--
            }
            for (fact in next) {
                ProgressManager.checkCanceled()
                if (fact in previous) continue

                val current = updated[fact]
                if (current == null) pathCount += fact.pathCount
                references++
                if (pathCount > limit || references > 4L * limit) return null

                updated[fact] = (current ?: persistentHashSetOf()).adding(group)
            }
            return Index(limit, updated.build(), pathCount, references)
        }

        private fun factsOf(inputs: Collection<ExternalConformanceInputs>): Set<Fact> =
            inputs.singleOrNull()?.facts ?: buildSet { inputs.forEach { addAll(it.facts) } }
    }

    /** A disk lookup can keep the same revision even when its staged counterpart appears or disappears. */
    class StagedChanges(private val paths: Set<Path>) {
        private val byParent = paths.groupBy(Path::getParent, Path::getFileName)
        private val ancestors = buildSet {
            for (path in paths) {
                ProgressManager.checkCanceled()
                for (parent in generateSequence(path.parent, Path::getParent)) {
                    if (!add(parent)) break
                }
            }
        }

        internal fun affects(fact: Fact): Boolean = when (fact) {
            is SelectedFile -> fact.path in paths
            is Watch -> fact.path in paths
            is Miss -> {
                val directory = fact.entries.path
                val names = fact.entries.names
                if (names.isEmpty()) directory in ancestors else byParent[directory]?.any { it in names } == true
            }
        }
    }

    class Pool {
        private val facts = Interner.createWeakInterner<Fact>()
        private val sets = Interner.createWeakInterner<Set<Fact>>()

        internal fun inputs(
            files: Set<Path>,
            revisions: Map<Path, DiskRevision>,
            misses: Set<DirectoryMisses>,
        ): ExternalConformanceInputs {
            val inputs = buildSet {
                files.mapTo(this) { facts.intern(SelectedFile(it)) }
                revisions.mapTo(this) { (path, revision) -> facts.intern(Watch(path, revision)) }
                misses.mapTo(this) { facts.intern(Miss(it)) }
            }
            return ExternalConformanceInputs(sets.intern(inputs))
        }
    }

    /** Shares disk and editor observations within one validation pass. */
    class Check(private val requireSameDirectories: Boolean = false) {
        private val disk = mutableMapOf<Path, DiskRevision?>()
        private val directories = mutableMapOf<Path, DiskRevision?>()
        private val checked = IdentityHashMap<Fact, Boolean>()
        private val unsaved by lazy {
            runReadActionBlocking {
                val manager = FileDocumentManager.getInstance()
                manager.unsavedDocuments.mapNotNullTo(hashSetOf()) { localPath(manager.getFile(it)) }
            }
        }

        fun current(inputs: ExternalConformanceInputs): Boolean = inputs.facts.all(::current)

        internal fun current(fact: Fact): Boolean {
            ProgressManager.checkCanceled()
            return checked.getOrPut(fact) {
                try {
                    when (fact) {
                        is SelectedFile -> fact.path !in unsaved
                        is Watch -> observe(disk, fact.path, followLinks = false) == fact.revision
                        is Miss -> {
                            val miss = fact.entries
                            val actual = observe(directories, miss.path, followLinks = true, likelyMissing = miss.revision == null)
                            (!requireSameDirectories || actual == miss.revision) &&
                                miss.isCurrent(actual, refreshHint = !requireSameDirectories) {
                                    observe(disk, it, followLinks = false, likelyMissing = true) == null
                                }
                        }
                    }
                } catch (_: IOException) {
                    false
                } catch (_: DirectoryIteratorException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            }
        }

        private fun observe(
            checked: MutableMap<Path, DiskRevision?>,
            path: Path,
            followLinks: Boolean,
            likelyMissing: Boolean = false,
        ): DiskRevision? {
            if (path !in checked) {
                checked[path] = DiskRevision.read(path, followLinks, likelyMissing)
            }
            return checked[path]
        }
    }

    internal sealed interface Fact {
        val pathCount: Int get() = 1
    }

    private data class SelectedFile(val path: Path) : Fact
    private data class Watch(val path: Path, val revision: DiskRevision) : Fact
    private class Miss(val entries: DirectoryMisses) : Fact {
        private val hash = entries.hashCode()
        override val pathCount: Int get() = entries.pathCount

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean =
            this === other || other is Miss && hash == other.hash && entries == other.entries
    }

    /** Reuses parsed source and immutable watches during one rebuild, without reusing disk observations. */
    class Capture(
        private val projectText: (Path) -> CharSequence,
        predefinedMacros: List<String?>,
        private val pool: Pool = Pool(),
    ) {
        private class LookupParent(val revision: DiskRevision?, val cannotContainFiles: Boolean) {
            val missing = linkedSetOf<Path>()
        }
        private data class Source(val path: Path, val revision: DiskRevision?)
        private data class Parsed(val facts: CompilerLookups?)

        private val macros = macroNames(predefinedMacros)
        private val parsed = WeightedCache<Source, Parsed>(MAX_PARSED_BYTES, MAX_PARSED_SOURCES)
        /**
         * The depfile lists selected files. Also observe candidates that could have changed lookup
         * precedence, using parent revisions to skip rechecking unchanged sets of missing entries.
         */
        fun inputs(
            files: Set<Path>,
            directories: Set<Path>,
            started: FileTime,
            sources: List<Path>,
            entry: CharSequence? = null,
        ): ExternalConformanceInputs? {
            if (files.size > MAX_FILES) return null
            val predefined = macros ?: return null

            return try {
                val revisions = linkedMapOf<Path, DiskRevision>()
                val lookupDirectories = linkedMapOf<Path, LookupParent>()
                val lookups = Lookups(predefined)
                if (entry != null && !lookups.add(CompilerLookups.scan(entry, MAX_SOURCE_CHARS))) return null
                for (source in sources) {
                    ProgressManager.checkCanceled()
                    if (source.isLiterateSlangSource()) return null
                    val facts = cachedLookups(Source(source, null)) {
                        CompilerLookups.scan(projectText(source), MAX_SOURCE_CHARS)
                    }
                    if (!lookups.add(facts)) return null
                }

                var bytesRemaining = MAX_EXTERNAL_BYTES
                for (file in files) {
                    ProgressManager.checkCanceled()
                    if (file.isSerializedSlangModule() || file.isLiterateSlangSource()) return null
                    val version = DiskRevision.read(file, followLinks = false) ?: return null
                    if (!version.regularFile || !version.predates(started) || version.size > bytesRemaining) {
                        return null
                    }
                    bytesRemaining -= version.size
                    // A provider without ctime can miss an edit with a restored modification time.
                    val facts = if (version.canReuseBytes) {
                        cachedLookups(Source(file, version)) { readLookups(file, version) }
                    } else {
                        readLookups(file, version)
                    }
                    if (!lookups.add(facts)) return null
                    revisions[file] = version
                }
                if (!lookups.isLiteral()) return null
                if (lookups.names.isEmpty() && files.isEmpty()) return NONE

                val unaccountedInputs = files.toMutableSet()
                var watchedPaths = revisions.size
                var checks = 0
                for (path in lookups.names) {
                    if (path.any { it.toString() == ".." } || !path.isAbsolute && path.root != null) return null
                    val candidates = if (path.isAbsolute) {
                        sequenceOf(path.normalize())
                    } else {
                        directories.asSequence().map { it.resolve(path).normalize() }
                    }
                    for (candidate in candidates) {
                        ProgressManager.checkCanceled()
                        checks++
                        if (checks > MAX_BATCH_LOOKUPS) return null
                        unaccountedInputs.remove(candidate)
                        if (candidate in revisions) continue

                        val parent = candidate.parent ?: return null
                        val observed = lookupDirectories.getOrPut(parent) {
                            watchedPaths++
                            if (watchedPaths > MAX_BATCH_WATCHES) return null
                            // Follow the requested path on validation too. A missing directory can
                            // appear through an intermediate symlink without changing its ancestor.
                            val version = DiskRevision.read(parent, followLinks = true, likelyMissing = true)
                            if (version != null && (version.kind == DiskRevision.Kind.OTHER || !version.predates(started))) {
                                return null
                            }
                            LookupParent(version, version?.directory != true || isEmptyDirectory(parent))
                        }
                        val name = candidate.fileName
                        if (observed.cannotContainFiles || name in observed.missing) continue

                        val version = DiskRevision.read(candidate, followLinks = false, likelyMissing = true)
                        watchedPaths++
                        if (watchedPaths > MAX_BATCH_WATCHES) return null
                        if (version == null) {
                            observed.missing.add(name)
                            continue
                        }
                        // Precompiled modules can change validity when inputs outside the depfile change.
                        if (version.kind == DiskRevision.Kind.OTHER || !version.predates(started) || candidate.isSerializedSlangModule()) {
                            return null
                        }
                        if (!version.directory && unaccountedInputs.isNotEmpty()) {
                            unaccountedInputs.remove(candidate.toRealPath())
                        }
                        revisions[candidate] = version
                    }
                }
                if (unaccountedInputs.isNotEmpty()) return null
                val misses = lookupDirectories.mapNotNullTo(hashSetOf()) { (path, parent) ->
                    if (parent.cannotContainFiles || parent.missing.isNotEmpty()) {
                        DirectoryMisses(path, parent.revision, parent.missing)
                    } else {
                        null
                    }
                }
                val inputs = pool.inputs(files, revisions, misses)
                inputs.takeIf { it.isCurrent(requireSameDirectories = true) }
            } catch (_: IOException) {
                null
            } catch (_: DirectoryIteratorException) {
                null
            } catch (_: InvalidPathException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }

        private fun readLookups(path: Path, version: DiskRevision): CompilerLookups? {
            val text = version.readBytes(path, followLinks = false).decodeToString(throwOnInvalidSequence = true)
            return CompilerLookups.scan(text, MAX_SOURCE_CHARS)
        }

        private inline fun cachedLookups(source: Source, parse: () -> CompilerLookups?): CompilerLookups? {
            parsed[source]?.let { return it.facts }
            val facts = parse()
            val weight = 256L + 2L * source.path.toString().length + (facts?.retainedBytes ?: 0)
            parsed.put(source, Parsed(facts), weight)
            return facts
        }
    }

    companion object {
        val NONE = ExternalConformanceInputs(emptySet())

        fun hasUnsaved(files: Set<Path>): Boolean = files.isNotEmpty() && runReadActionBlocking {
            val manager = FileDocumentManager.getInstance()
            manager.unsavedDocuments.any { localPath(manager.getFile(it)) in files }
        }

        private fun localPath(file: VirtualFile?): Path? =
            file?.takeIf { it.isInLocalFileSystem }?.toNioPath()?.toAbsolutePath()?.normalize()
    }
}

private class Lookups(predefined: Set<String>) {
    val names = linkedSetOf<Path>()
    private val macros = predefined.toMutableSet()
    private val identifiers = hashSetOf<String>()
    private var remainingChars = MAX_SOURCE_CHARS

    fun add(facts: CompilerLookups?): Boolean {
        if (facts == null || facts.characters > remainingChars) return false
        remainingChars -= facts.characters
        facts.includes.mapTo(names, IncludeOperand::path)
        macros.addAll(facts.macros)
        for ((paths, referencedIdentifiers) in facts.modules) {
            names.addAll(paths)
            identifiers.addAll(referencedIdentifiers)
        }
        return true
    }

    fun isLiteral(): Boolean = identifiers.none { it in macros }
}

private fun macroNames(definitions: List<String?>): Set<String>? = buildSet {
    for (definition in definitions.filterNotNull().filter(String::isNotBlank)) {
        add(CompilerLookups.macroIdentifier(definition) ?: return null)
    }
}

private const val MAX_FILES = 128
private const val MAX_EXTERNAL_BYTES = 8L * 1024 * 1024
private const val MAX_SOURCE_CHARS = 8 * 1024 * 1024
private const val MAX_BATCH_LOOKUPS = 64 * 1024
private const val MAX_PARSED_SOURCES = 512
private const val MAX_PARSED_BYTES = 8L * 1024 * 1024
private const val MAX_BATCH_WATCHES = 8192
