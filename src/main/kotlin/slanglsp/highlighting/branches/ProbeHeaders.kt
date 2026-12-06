package slanglsp.highlighting.branches

import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.file.Path
import slanglsp.analysis.DirectoryMisses
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache
import slanglsp.compiler.normalizedCompilerText
import slanglsp.language.PreprocessorDirectives

/** Project-local include lookups. Source text is only held while scanning or staging. */
internal class ProbeHeaders(private val byteBudget: Long = MAX_CACHED_BYTES) {
    data class Header(val size: Long, val lookups: IncludeLookups?)

    class Source(val disk: DiskRevision, val edited: CharSequence? = null) {
        val size = edited?.length?.toLong() ?: disk.size
        private var scannedText: String? = null

        fun scanText(path: Path): String = readText(path).also {
            // Retain text only in this probe. Without a reliable disk revision, staging must reread the file.
            if (edited != null || disk.canReuseBytes) scannedText = it
        }

        fun stagingText(path: Path): String {
            val text = scannedText ?: return readText(path)
            if (edited == null) disk.checkCurrent(path, followLinks = true)
            return text
        }

        private fun readText(path: Path): String {
            val contents = edited ?: disk.readBytes(path, followLinks = true).decodeToString(throwOnInvalidSequence = true)
            return contents.normalizedCompilerText().toString()
        }
    }

    private class Entry(source: Source, val header: Header) {
        private val disk = source.disk.takeIf { source.edited == null }
        private val edited = source.edited?.let(::WeakReference)

        fun matches(source: Source): Boolean =
            if (source.edited == null) disk == source.disk else edited?.get() === source.edited
    }

    private val entries = WeightedCache<Path, Entry>(byteBudget, MAX_CACHED_HEADERS)
    private val misses = WeightedCache<Path, DirectoryMisses>(MAX_MISSING_BYTES, MAX_MISSING_DIRECTORIES)
    private var revision = 0L

    private class Directory(val revision: DiskRevision?, val knownMissing: Set<Path>) {
        val newlyMissing = mutableSetOf<Path>()
        var reused = false
    }

    /** Directory observations are local to one include walk; only proven misses survive it. */
    inner class Lookup {
        private val directories = mutableMapOf<Path, Directory>()

        fun revision(path: Path): DiskRevision? {
            val parent = path.parent ?: return revision(path, likelyMissing = true)
            val directory = directories.getOrPut(parent) {
                val revision = directoryRevision(parent, likelyMissing = true)
                val known = revision?.let { misses.getCurrent(parent) { hint -> hint.revision == it } }
                Directory(revision, known?.names.orEmpty())
            }
            if (directory.revision == null) return revision(path, likelyMissing = true)

            val name = path.fileName
            if (name in directory.knownMissing) {
                directory.reused = true
                return null
            }

            val entry = try {
                DiskRevision.read(path, followLinks = false, likelyMissing = true)
            } catch (_: IOException) {
                return null
            }
            if (entry == null) {
                directory.newlyMissing.add(name)
                return null
            }

            // A dangling symlink can acquire a target without changing the watched directory.
            return if (entry.kind == DiskRevision.Kind.OTHER) {
                revision(path, likelyMissing = true)
            } else {
                entry.takeIf { it.regularFile }
            }
        }

        fun finish(): Boolean {
            for ((path, directory) in directories) {
                ProgressManager.checkCanceled()
                if (!directory.reused && directory.newlyMissing.isEmpty()) continue

                val version = checkNotNull(directory.revision)
                if (directoryRevision(path) != version) return false
                if (directory.newlyMissing.isEmpty()) continue

                synchronized(misses) {
                    val known = misses[path]?.takeIf { it.revision == version }?.names.orEmpty()
                    val names = known + directory.newlyMissing
                    val bytes = 384L + 4L * path.toString().length + names.sumOf { 96L + 4L * it.toString().length }
                    if (bytes <= MAX_MISSING_BYTES) {
                        misses.put(path, DirectoryMisses(path, version, java.util.Set.copyOf(names)), bytes)
                    }
                }
            }
            return true
        }
    }

    fun read(path: Path, source: Source, remaining: Long): Header? {
        if (source.size > remaining) {
            return null
        }
        val before = synchronized(this) {
            entries[path]?.takeIf { it.matches(source) }?.let { return it.header }
            revision
        }

        val text = source.scanText(path)
        val lookups = PreprocessorDirectives.scan(text).completeDirectives?.let { IncludeLookups.scan(text, it) }
        val header = Header(source.size, lookups)
        // Account for the per-path entry, lookup records and their parsed paths.
        val weight = 256L + 4L * path.toString().length +
            lookups?.includes.orEmpty().sumOf { 128L + 4L * it.path.toString().length }
        if (weight <= byteBudget) {
            synchronized(this) {
                if (revision == before) {
                    entries.put(path, Entry(source, header), weight)
                }
            }
        }
        return header
    }

    @Synchronized
    fun invalidate(paths: Set<Path>, directories: Set<Path> = emptySet()) {
        revision++
        for (path in paths) {
            entries.remove(path)
        }
        if (directories.isNotEmpty()) entries.removeKeysMatching { it.isWithin(directories) }
    }

    companion object {
        private const val MAX_CACHED_HEADERS = 1024
        private const val MAX_CACHED_BYTES = 16L * 1024 * 1024
        private const val MAX_MISSING_DIRECTORIES = 256
        private const val MAX_MISSING_BYTES = 1024L * 1024

        fun revision(path: Path, likelyMissing: Boolean = false): DiskRevision? = try {
            DiskRevision.read(path, followLinks = true, likelyMissing = likelyMissing)?.takeIf(DiskRevision::regularFile)
        } catch (_: IOException) {
            null
        }
    }
}

internal fun Path.isWithin(directories: Set<Path>): Boolean {
    var ancestor: Path? = this
    while (ancestor != null) {
        if (ancestor in directories) return true
        ancestor = ancestor.parent
    }
    return false
}

private fun directoryRevision(path: Path, likelyMissing: Boolean = false): DiskRevision? = try {
    DiskRevision.read(path, followLinks = true, likelyMissing = likelyMissing)?.takeIf { it.directory && it.canReuseBytes }
} catch (_: IOException) {
    null
}
