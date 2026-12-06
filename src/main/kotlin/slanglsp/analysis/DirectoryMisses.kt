package slanglsp.analysis

import com.intellij.openapi.progress.ProgressManager
import java.nio.file.Files
import java.nio.file.Path

/** Missing entries in one directory. An empty set represents a missing, non-directory, or empty parent. */
internal data class DirectoryMisses(private val watch: Watch, val revision: DiskRevision?) {
    constructor(path: Path, revision: DiskRevision?, names: Set<Path> = emptySet()) : this(Watch(path, names), revision)

    val path: Path get() = watch.path
    val names: Set<Path> get() = watch.names
    val pathCount: Int get() = 1 + names.size

    fun isCurrent(): Boolean = watch.isCurrent(revision)

    /** The supplied observations can be shared within a pass. A new hint requires fresh ones. */
    fun isCurrent(
        actual: DiskRevision?,
        refreshHint: Boolean = false,
        isMissing: (Path) -> Boolean = ::entryIsMissing,
    ): Boolean {
        if (watch.covers(actual, revision)) return true

        return if (refreshHint && actual?.canReuseBytes == true) {
            watch.isCurrent(revision)
        } else {
            watch.allMissing(isMissing)
        }
    }

    /** Equal lookup groups can share proofs without changing any inventory's discovery revision. */
    data class Watch(val path: Path, val names: Set<Path>) {
        @Volatile
        private var validated: DiskRevision? = null

        fun isCurrent(original: DiskRevision?): Boolean {
            val observed = readDirectory(likelyMissing = original == null)
            if (covers(observed, original)) return true
            if (observed?.canReuseBytes != true) return allMissing(::entryIsMissing)

            return synchronized(this) {
                // A concurrent inventory may have verified the new revision. Sample again
                // after joining it, and only publish a hint which brackets the actual checks.
                val current = readDirectory()
                if (covers(current, original)) return@synchronized true
                if (!allMissing(::entryIsMissing)) return@synchronized false
                if (current?.canReuseBytes == true) {
                    if (readDirectory() != current) return@synchronized false
                    validated = current
                }
                true
            }
        }

        private fun readDirectory(likelyMissing: Boolean = false): DiskRevision? =
            DiskRevision.read(path, followLinks = true, likelyMissing = likelyMissing)

        fun covers(actual: DiskRevision?, original: DiskRevision?): Boolean =
            actual?.directory != true || actual.canReuseBytes && (actual == original || actual == validated)

        fun allMissing(isMissing: (Path) -> Boolean): Boolean = if (names.isEmpty()) {
            isEmptyDirectory(path)
        } else {
            names.all {
                ProgressManager.checkCanceled()
                isMissing(path.resolve(it))
            }
        }
    }
}

private fun entryIsMissing(path: Path): Boolean = DiskRevision.read(path, followLinks = false, likelyMissing = true) == null

internal fun isEmptyDirectory(path: Path): Boolean = Files.newDirectoryStream(path).use { !it.iterator().hasNext() }
