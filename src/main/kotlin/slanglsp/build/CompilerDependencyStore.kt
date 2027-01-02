package slanglsp.build

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.FileTime
import java.util.HexFormat
import slanglsp.analysis.DirectoryMisses
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.sha256

private const val MAX_BYTES = 4 * 1024 * 1024
private val json = Gson()

private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(sha256(bytes))

internal fun dependencyDigest(value: Any): String = digest(json.toJson(value).encodeToByteArray())

internal data class CompilerEntry(val source: String, val name: String, val stage: String, val variant: ShaderVariant)

/** Only dependency evidence is durable. No source text, process output or executable command is replayed. */
internal data class DependencyRecord(
    val entry: CompilerEntry,
    val environment: String,
    val inputs: Map<String, String>,
    val misses: List<String> = emptyList(),
)

/** Project-private system cache. Accessed serially on the IO dispatcher. */
internal class CompilerDependencyStore(private val path: Path) {
    private class Saved(val record: DependencyRecord, val bytes: ByteArray)

    private val records by lazy { read() }

    fun snapshot(): List<DependencyRecord> = records.values.map { it.record }

    fun replace(entry: CompilerEntry, record: DependencyRecord?) {
        if (records[entry]?.record == record) return
        records.remove(entry)
        if (record != null) {
            val data = json.toJson(record)
            val bytes = "${digest(data.encodeToByteArray())} $data\n".encodeToByteArray()
            if (bytes.size <= MAX_BYTES) records[entry] = Saved(record, bytes)
        }
        var size = records.values.sumOf { it.bytes.size }
        while (records.size > 512 || size > MAX_BYTES) {
            size -= records.getValue(records.keys.first()).bytes.size
            records.remove(records.keys.first())
        }
        try {
            val directory = Files.createDirectories(path.parent)
            val temporary = Files.createTempFile(directory, "dependencies-", ".tmp")
            try {
                Files.newOutputStream(temporary).buffered().use { stream ->
                    for (value in records.values) stream.write(value.bytes)
                }
                Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        } catch (_: IOException) {
            // Cache eviction, a full disk or an unavailable atomic move must not fail a build.
        }
    }

    private fun read(): LinkedHashMap<CompilerEntry, Saved> {
        val result = linkedMapOf<CompilerEntry, Saved>()
        try {
            val revision = DiskRevision.read(path, followLinks = false) ?: return result
            if (!revision.regularFile || revision.size > MAX_BYTES) return result
            val text = revision.readBytes(path, followLinks = false).decodeToString()
            for (line in text.lineSequence()) {
                if (line.length <= 65 || result.size == 512) continue
                val data = line.substring(65)
                if (digest(data.encodeToByteArray()) != line.take(64)) continue
                val record = decode(data) ?: continue
                result[record.entry] = Saved(record, "$line\n".encodeToByteArray())
            }
        } catch (_: IOException) {
            return linkedMapOf()
        }
        return result
    }

    private fun decode(data: String): DependencyRecord? {
        // Gson can assign null to non-null Kotlin fields. Copy through the checked constructors
        // before exposing anything to the compiler, including the list and map elements.
        return try {
            val record = json.fromJson(data, DependencyRecord::class.java) ?: return null
            val entry = record.entry.copy(variant = record.entry.variant.snapshot())
            val inputs = checkedInputs(record.inputs)
            if (inputs.size !in 1..512 || entry.source !in inputs || !entry.variant.isValid()) return null
            val misses = record.misses.toList()
            if (misses.size > 2048 || misses.any { !Path.of(it).isAbsolute || Path.of(it).parent == null }) return null
            record.copy(entry = entry, inputs = inputs, misses = misses).takeIf { json.toJson(it) == data }
        } catch (_: JsonParseException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NullPointerException) {
            null
        }
    }

    private fun checkedInputs(values: Map<out String?, String?>): Map<String, String> =
        values.entries.associate { (key, value) -> requireNotNull(key) to requireNotNull(value) }
}

/** Depfiles omit negative lookups. Track possible alternate resolutions, including nested paths. */
internal class DependencySearch(private val candidates: Set<Path>) {
    val paths = candidates.map { it.toString().replace('\\', '/') }
    // Many includes can miss in the same search root. DirectoryMisses brackets
    // the first probe with directory revisions and refuses to skip symlinks.
    private val directories = candidates.groupBy({ it.parent }, { it.fileName })
        .map { (directory, names) -> DirectoryMisses(directory, null, names.toSet()) }
    private val allMissing by lazy { dependencyDigest(candidates.map { listOf(it.toString(), null) }) }

    fun revision(started: FileTime? = null): String? = try {
        if (directories.all { it.isCurrent() }) allMissing
        else dependencyDigest(candidates.map { path ->
            ProgressManager.checkCanceled()
            val revision = DiskRevision.read(path, followLinks = true, likelyMissing = true)
            if (revision != null && started != null && !revision.predates(started)) return null
            listOf(path.toString(), revision?.toString())
        })
    } catch (_: IOException) {
        null
    }
}

internal fun dependencySearch(
    roots: List<Path>,
    source: Path,
    inputs: Set<Path>,
    misses: Set<Path> = emptySet(),
): DependencySearch? {
    if (roots.size > 2048 || inputs.size > 512) return null
    val bases = roots.toMutableSet()
    for (input in inputs) bases.add(input.parent ?: return null)
    val candidates = sortedSetOf<Path>()
    val names = hashSetOf<Path>()
    for (input in inputs) {
        if (input == source) continue
        var base = input.parent
        while (base != null) {
            if (base in bases) names.add(base.relativize(input))
            if (names.size.toLong() * bases.size > 2048) return null
            base = base.parent
        }
    }
    // Bound both the number of VFS watches and the negative filesystem probes per entry.
    for (name in names) {
        for (base in bases) {
            val candidate = base.resolve(name)
            if (candidate !in inputs) candidates.add(candidate)
        }
    }
    candidates.addAll(misses)
    return if (candidates.size <= 2048) DependencySearch(candidates) else null
}
