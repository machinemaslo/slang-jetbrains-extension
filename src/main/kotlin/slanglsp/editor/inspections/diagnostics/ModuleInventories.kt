package slanglsp.editor.inspections.diagnostics

import com.intellij.util.containers.Interner
import java.nio.file.Path
import slanglsp.analysis.DirectoryMisses
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache

/** Bounds lookup data across the inspection run. Keys own no source snapshots. */
internal class ModuleInventories(val watches: DiagnosticWatches = DiagnosticWatches()) {
    class Key
    class Entry(val macros: List<String>, val inputs: DiagnosticInputs)
    private data class IncludeOrder(val sourceDirectories: List<Path>, val searchPaths: List<Path>)

    private val entries = WeightedCache<Key, Entry>(8L * 1024 * 1024, 128)
    private val orderedIncludes = WeightedCache<IncludeOrder, Hashed<List<Path>>>(512L * 1024, 128)

    fun includes(sourceDirectories: List<Path>, searchPaths: List<Path>): Hashed<List<Path>> {
        val key = IncludeOrder(sourceDirectories, searchPaths)
        return orderedIncludes[key] ?: Hashed(
            buildSet {
                add(sourceDirectories.first())
                addAll(searchPaths)
                addAll(sourceDirectories)
            }.toList(),
        ).also {
            val bytes = 192L + 8L * it.value.size +
                sourceDirectories.sumOf { path -> 64L + 2L * path.toString().length } +
                searchPaths.sumOf { path -> 64L + 2L * path.toString().length }
            orderedIncludes.put(key, it, bytes)
        }
    }

    operator fun get(key: Key): Entry? = entries[key]

    fun remember(entry: Entry): Key? {
        val key = Key()
        val bytes = entry.inputs.exclusiveBytes + 256L + entry.macros.sumOf { 48L + 2L * it.length }
        entries.put(key, entry, bytes, entry.inputs.sharedMissWeights)
        return key.takeIf { entries[it] != null }
    }

    fun remove(key: Key) = entries.remove(key)
}

/** Holds no strong references to lookups after their last inventory is released. */
internal class DiagnosticWatches {
    private val missingNames = Interner.createWeakInterner<MissingNameSet>()
    private val missingDirectories = Interner.createWeakInterner<DirectoryMisses.Watch>()

    fun share(path: Path, revision: DiskRevision?, names: Set<Path>): DirectoryMisses {
        val shared = if (names.isEmpty()) emptySet() else missingNames.intern(MissingNameSet(names))
        val watch = missingDirectories.intern(DirectoryMisses.Watch(path, shared))
        return DirectoryMisses(watch, revision)
    }
}
