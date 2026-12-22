package slanglsp.renderdoc

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

private const val MAX_BYTES = 32 * 1024 * 1024
private const val CHECKSUM_SIZE = 32

internal data class ImportedCapture(val revision: CaptureRevision, val metadata: CaptureMetadata)

/** A single writer publishes immutable snapshots after a successful disk replacement. */
internal class CaptureStore(
    private val file: Path,
    private var capacity: Int = 128,
    private var retain: Boolean = true,
) {
    private data class Pointer(val revision: CaptureRevision, val fingerprint: String, val digest: String)
    private data class Snapshot(val pointers: List<Pointer>, val metadata: Map<String, CaptureMetadata>)
    private data class Archive(
        val version: Int,
        val pointers: List<Pointer>,
        val metadata: Map<String, CaptureMetadata>,
        val modules: Map<String, ShaderModule>,
        val references: Map<String, List<String>>,
    )

    private val gson = Gson()
    private class Index(snapshot: Snapshot) {
        val pointers = snapshot.pointers.associateBy { it.revision.path }
        val metadata = snapshot.metadata
        val candidates = snapshot.pointers.mapTo(hashSetOf()) { it.fingerprint }
    }

    @Volatile
    private var index = Index((if (retain) load() else null) ?: Snapshot(emptyList(), emptyMap()))

    fun metadata(digest: String) = index.metadata[digest]

    fun configure(limit: Int, persistent: Boolean, clear: Boolean) {
        capacity = limit.coerceIn(1, 128)
        retain = persistent
        if (!retain || clear) Files.deleteIfExists(file)
        if (clear) {
            index = Index(Snapshot(emptyList(), emptyMap()))
        } else {
            publish(index.pointers.toMutableMap(), index.metadata.toMutableMap())
        }
    }

    fun lookup(revision: CaptureRevision): CaptureMetadata? {
        val current = index
        val pointer = current.pointers[revision.path] ?: return null
        return if (pointer.revision == revision) current.metadata[pointer.digest]?.takeIf {
            it.analysis.version == ANALYSIS_VERSION
        } else null
    }

    fun duplicate(revision: CaptureRevision, fingerprint: String): CaptureMetadata? =
        if (fingerprint in index.candidates) index.metadata[revision.sha256()]?.takeIf {
            it.analysis.version == ANALYSIS_VERSION
        } else null

    fun save(capture: ImportedCapture, fingerprint: String) {
        val (revision, data) = capture
        val pointers = index.pointers.toMutableMap()
        val metadata = index.metadata.toMutableMap()
        pointers.remove(revision.path)
        pointers[revision.path] = Pointer(revision, fingerprint, data.sha256)
        metadata[data.sha256] = data
        publish(pointers, metadata)
    }

    private fun publish(pointers: MutableMap<String, Pointer>, metadata: MutableMap<String, CaptureMetadata>) {
        while (pointers.size > capacity) pointers.remove(pointers.keys.first())

        // Evict the oldest imports first, keeping shared metadata until its last pointer goes.
        while (true) {
            metadata.keys.retainAll(pointers.values.mapTo(hashSetOf()) { it.digest })
            val snapshot = Snapshot(pointers.values.toList(), metadata)
            val modules = hashMapOf<String, ShaderModule>()
            val references = metadata.mapValues { (_, capture) ->
                modules.putAll(capture.analysis.shaders)
                capture.analysis.shaders.keys.toList()
            }
            val compact = metadata.mapValues { (_, capture) ->
                capture.copy(analysis = capture.analysis.copy(shaders = emptyMap()))
            }
            val archive = Archive(ANALYSIS_VERSION, snapshot.pointers, compact, modules, references)
            val bytes = gson.toJson(archive).toByteArray()
            if (bytes.size <= MAX_BYTES) {
                if (retain) replace(bytes)
                index = Index(expand(archive))
                return
            }
            pointers.remove(pointers.keys.first())
        }
    }

    private fun expand(archive: Archive): Snapshot {
        val captures = archive.metadata.mapValues { (id, capture) ->
            val shaders = archive.references.getValue(id).associateWith(archive.modules::getValue)
            capture.copy(analysis = capture.analysis.copy(shaders = shaders))
        }
        return Snapshot(archive.pointers, captures)
    }

    private fun load(): Snapshot? {
        try {
            val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_BYTES + CHECKSUM_SIZE + 1) }
            if (bytes.size !in (CHECKSUM_SIZE + 1)..(MAX_BYTES + CHECKSUM_SIZE)) return null
            val body = bytes.copyOfRange(CHECKSUM_SIZE, bytes.size)
            if (!checksum(body).contentEquals(bytes.copyOf(CHECKSUM_SIZE))) return null
            val root = JsonParser.parseString(body.decodeToString())
            if (!root.isJsonObject) return null
            // Preserve legacy revisions, fingerprints and headers. Never pass metadata-only
            // records off as analyzed frames; upgrade each independently on its next import.
            if (!root.asJsonObject.has("version")) {
                val metadata = root.asJsonObject.get("metadata") ?: return null
                if (!metadata.isJsonObject || root.asJsonObject.get("pointers")?.isJsonArray != true) return null
                for (capture in metadata.asJsonObject.entrySet()) {
                    if (!capture.value.isJsonObject) return null
                    capture.value.asJsonObject.add("analysis", gson.toJsonTree(FrameAnalysis(version = 1)))
                }
                return gson.fromJson(root, Snapshot::class.java)
            }
            // Version 2 has the same archive structure but lacks field types and allocation sizes.
            // Keep its associations; lookup and duplicate require fresh analysis on reimport.
            if (root.asJsonObject.get("version").asInt !in 2..ANALYSIS_VERSION) return null
            return expand(gson.fromJson(root, Archive::class.java))
        } catch (_: IOException) {
            return null
        } catch (_: JsonParseException) {
            return null
        } catch (_: NoSuchElementException) {
            return null
        }
    }

    private fun replace(body: ByteArray) {
        Files.createDirectories(file.parent)
        val temporary = Files.createTempFile(file.parent, "captures-", ".tmp")
        try {
            Files.newOutputStream(temporary).use {
                it.write(checksum(body))
                it.write(body)
            }
            try {
                Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, file, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun checksum(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
