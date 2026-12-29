package slanglsp.renderdoc

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonIOException
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.lang.ref.SoftReference
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val MAX_BYTES = 128 * 1024 * 1024
private const val CHECKSUM_SIZE = 32
private const val MAX_EXPANDED = 256L * 1024 * 1024
private const val EVENTS_PER_PAGE = 4096
private val frameName = Regex("[a-f0-9]{64}\\.frame")

internal fun Path.frameDirectory(): Path = resolveSibling("$fileName.frames")

internal data class ImportedCapture(val revision: CaptureRevision, val metadata: CaptureMetadata)

/** A single writer publishes immutable snapshots after a successful disk replacement. */
internal class CaptureStore(
    private val file: Path,
    private var capacity: Int = 128,
    private var retain: Boolean = true,
) {
    private data class Pointer(val revision: CaptureRevision, val fingerprint: String, val digest: String)
    private data class Chunk(val name: String, val bytes: Int)
    private data class Page(val name: String, val bytes: Int, val events: List<Chunk>? = null) {
        fun chunks() = sequence {
            yield(Chunk(name, bytes))
            yieldAll(events.orEmpty())
        }

        val total get() = bytes.toLong() + events.orEmpty().sumOf { it.bytes.toLong() }
    }

    private class EventPage(val events: List<FrameEvent>, val layouts: IntArray)
    private data class Snapshot(
        val pointers: List<Pointer>, val metadata: Map<String, CaptureMetadata>, val pages: Map<String, Page> = emptyMap(),
    )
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
        val pages = snapshot.pages
        val loaded = ConcurrentHashMap<String, SoftReference<CaptureMetadata>>()
        val candidates = snapshot.pointers.mapTo(hashSetOf()) { it.fingerprint }
    }

    @Volatile
    private var index = Index((if (retain) load() else null) ?: Snapshot(emptyList(), emptyMap()))

    fun metadata(digest: String) = index.metadata[digest]

    /** Discovery checks the catalog without inflating every disabled or historical frame. */
    fun cachedDigest(revision: CaptureRevision): String? {
        val current = index
        val pointer = current.pointers[revision.path]?.takeIf { it.revision == revision } ?: return null
        val page = current.pages[pointer.digest]
        if (page != null) {
            for ((name, bytes) in page.chunks()) {
                if (!frameName.matches(name) || bytes !in 1..MAX_BYTES) return null
                val path = file.frameDirectory().resolve(name)
                if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(path) != bytes.toLong()) {
                    return null
                }
            }
        }
        return current.metadata[pointer.digest]?.takeIf { it.analysis.version == ANALYSIS_VERSION }?.sha256
    }

    private fun <T> readChunk(chunk: Chunk, type: Class<T>): T? {
        if (!frameName.matches(chunk.name) || chunk.bytes !in 1..MAX_BYTES) return null
        val path = file.frameDirectory().resolve(chunk.name)
        val bytes = Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(chunk.bytes + 1)
        }
        if (bytes.size != chunk.bytes || pageName(bytes) != chunk.name) return null
        return decode(bytes, type)
    }

    private fun Index.frame(digest: String): CaptureMetadata? {
        val page = pages[digest] ?: return metadata[digest]
        loaded[digest]?.get()?.let { return it }
        return try {
            val header = readChunk(Chunk(page.name, page.bytes), CaptureMetadata::class.java) ?: return null
            val capture = if (page.events == null) header else {
                val events = arrayListOf<FrameEvent>()
                val pool = hashMapOf<ResourceAccess, ResourceAccess>()
                for (chunk in page.events) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val data = readChunk(chunk, EventPage::class.java) ?: return null
                    if (data.events.size !in 1..EVENTS_PER_PAGE || data.layouts.size != data.events.size) return null
                    for ((index, row) in data.events.withIndex()) {
                        if (row.id <= (events.lastOrNull()?.id ?: -1L)) return null
                        val ref = data.layouts[index]
                        val layout = if (ref == -1) row.descriptors else events.getOrNull(ref)?.descriptors ?: return null
                        events.add(row.compact(layout, pool))
                    }
                }
                header.copy(analysis = header.analysis.copy(events = events))
            }
            if (capture.sha256 != digest || capture.analysis.version != ANALYSIS_VERSION) return null
            loaded[digest] = SoftReference(capture)
            capture
        } catch (_: IOException) {
            null
        } catch (_: JsonParseException) {
            null
        }
    }

    fun configure(limit: Int, persistent: Boolean, clear: Boolean) {
        capacity = limit.coerceIn(1, 128)
        retain = persistent
        if (!retain || clear) Files.deleteIfExists(file)
        if (clear) {
            index = Index(Snapshot(emptyList(), emptyMap()))
            prune(emptySet())
        } else {
            val latest = index.pointers.values.toList().takeLast(capacity)
            val metadata = if (retain) index.metadata else latest.mapNotNull { pointer ->
                index.frame(pointer.digest)?.let { pointer.digest to it }
            }.toMap()
            publish(latest.filter { it.digest in metadata }.associateBy { it.revision.path }.toMutableMap(),
                metadata.toMutableMap(), null)
        }
    }

    fun lookup(revision: CaptureRevision): CaptureMetadata? {
        val current = index
        val pointer = current.pointers[revision.path] ?: return null
        return if (pointer.revision == revision) current.frame(pointer.digest)?.takeIf {
            it.analysis.version == ANALYSIS_VERSION
        } else null
    }

    fun duplicate(revision: CaptureRevision, fingerprint: String): CaptureMetadata? =
        if (fingerprint in index.candidates) index.frame(revision.sha256())?.takeIf {
            it.analysis.version == ANALYSIS_VERSION
        } else null

    fun save(capture: ImportedCapture, fingerprint: String) {
        val (revision, data) = capture
        val pointers = index.pointers.toMutableMap()
        val metadata = index.metadata.toMutableMap()
        pointers.remove(revision.path)
        pointers[revision.path] = Pointer(revision, fingerprint, data.sha256)
        metadata[data.sha256] = data
        publish(pointers, metadata, data)
    }

    private fun publish(
        pointers: MutableMap<String, Pointer>, metadata: MutableMap<String, CaptureMetadata>, changed: CaptureMetadata?,
    ) {
        while (pointers.size > capacity) pointers.remove(pointers.keys.first())
        metadata.keys.retainAll(pointers.values.mapTo(hashSetOf()) { it.digest })
        if (!retain) {
            index = Index(Snapshot(pointers.values.toList(), metadata))
            prune(emptySet())
            return
        }
        val reused = changed != null && index.loaded[changed.sha256]?.get() === changed
        val pages = index.pages.filterKeys { it in metadata && (reused || it != changed?.sha256) }.toMutableMap()
        for ((digest, capture) in metadata) {
            if (digest in pages || capture.analysis.version != ANALYSIS_VERSION) continue
            pages[digest] = persist(capture) ?: continue
        }
        while (pages.values.sumOf { it.total } > MAX_BYTES) {
            val oldest = pointers.remove(pointers.keys.first()) ?: break
            if (pointers.values.none { it.digest == oldest.digest }) {
                pages.remove(oldest.digest)
                metadata.remove(oldest.digest)
            }
        }
        val headers = metadata.mapValues { (digest, capture) ->
            if (digest in pages) capture.copy(analysis = FrameAnalysis(version = ANALYSIS_VERSION)) else capture
        }
        val persistent = Snapshot(pointers.values.filter { it.digest in pages }, headers.filterKeys { it in pages }, pages)
        replace(gson.toJson(persistent).encodeToByteArray(), file, includeChecksum = true)
        val next = Index(Snapshot(pointers.values.toList(), headers, pages))
        for (digest in pages.keys) {
            val cached = if (digest == changed?.sha256) SoftReference(changed) else index.loaded[digest]
            if (cached != null) next.loaded[digest] = cached
        }
        index = next
        prune(pages.values.flatMapTo(hashSetOf()) { page -> page.chunks().map { it.name } })
    }

    private fun persist(capture: CaptureMetadata): Page? {
        var remaining = MAX_BYTES
        fun store(value: Any): Chunk? {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val bytes = encode(value) ?: return null
            remaining -= bytes.size
            if (remaining < 0) return null
            val chunk = Chunk(pageName(bytes), bytes.size)
            replace(bytes, file.frameDirectory().resolve(chunk.name), includeChecksum = false)
            return chunk
        }
        val frame = capture.analysis
        if (frame.events.size <= EVENTS_PER_PAGE) {
            val single = store(capture) ?: return null
            return Page(single.name, single.bytes)
        }
        val header = store(capture.copy(analysis = frame.copy(events = emptyList()))) ?: return null
        val chunks = arrayListOf<Chunk>()
        val layouts = IdentityHashMap<List<DescriptorSlot>, Int>()
        for (start in frame.events.indices step EVENTS_PER_PAGE) {
            val end = minOf(start + EVENTS_PER_PAGE, frame.events.size)
            val refs = IntArray(end - start) { -1 }
            val rows = List(end - start) { offset ->
                val event = frame.events[start + offset]
                val ref = if (event.descriptors.isEmpty()) null else layouts.putIfAbsent(event.descriptors, start + offset)
                if (ref == null) event else {
                    refs[offset] = ref
                    event.copy(descriptors = emptyList())
                }
            }
            chunks.add(store(EventPage(rows, refs)) ?: return null)
        }
        return Page(header.name, header.bytes, chunks)
    }

    private fun pageName(bytes: ByteArray) = HexFormat.of().formatHex(checksum(bytes)) + ".frame"

    private fun prune(keep: Set<String>) {
        val directory = file.frameDirectory()
        if (!Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(directory).use { files ->
            for (path in files) {
                val name = path.fileName.toString()
                if (name !in keep && frameName.matches(name)) Files.deleteIfExists(path)
            }
        }
    }

    private fun encode(archive: Any): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val compressed = GZIPOutputStream(buffer)
        var remaining = MAX_EXPANDED
        val output = object : FilterOutputStream(compressed) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                remaining -= length
                if (remaining < 0 || buffer.size() > MAX_BYTES) throw IOException()
                out.write(bytes, offset, length)
            }
        }
        return try {
            output.bufferedWriter().use { gson.toJson(archive, it) }
            if (buffer.size() <= MAX_BYTES) buffer.toByteArray() else null
        } catch (_: JsonIOException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun expand(archive: Archive): Snapshot {
        val captures = archive.metadata.mapValues { (id, capture) ->
            val shaders = archive.references.getValue(id).associateWith(archive.modules::getValue)
            capture.copy(analysis = capture.analysis.copy(shaders = shaders))
        }
        return Snapshot(archive.pointers, captures)
    }

    private fun <T> decode(body: ByteArray, type: Class<T>): T? {
        val input = object : FilterInputStream(GZIPInputStream(body.inputStream())) {
            var remaining = MAX_EXPANDED
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(bytes, offset, length)
                if (count > 0) remaining -= count
                if (remaining < 0) throw IOException()
                return count
            }
        }
        return input.bufferedReader().use { gson.fromJson(it, type) }
    }

    private fun load(): Snapshot? {
        try {
            val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_BYTES + CHECKSUM_SIZE + 1) }
            if (bytes.size !in (CHECKSUM_SIZE + 1)..(MAX_BYTES + CHECKSUM_SIZE)) return null
            val body = bytes.copyOfRange(CHECKSUM_SIZE, bytes.size)
            if (!checksum(body).contentEquals(bytes.copyOf(CHECKSUM_SIZE))) return null
            if (body.first() == 0x1f.toByte()) {
                val archive = decode(body, Archive::class.java) ?: return null
                if (archive.version != ANALYSIS_VERSION) return null
                return expand(archive)
            }
            val root = JsonParser.parseString(body.decodeToString())
            if (!root.isJsonObject) return null
            if (root.asJsonObject.has("pages")) {
                val catalog = gson.fromJson(root, Snapshot::class.java)
                if (catalog.pointers.size > 128 || catalog.pointers.any { it.digest !in catalog.pages }) return null
                if (catalog.pages.values.any { it.events.orEmpty().size > 245 || it.total !in 1..MAX_BYTES.toLong() }) return null
                return catalog
            }
            // Preserve legacy revisions, fingerprints and headers. Never pass metadata-only
            // records off as analyzed frames; upgrade each independently on its next import.
            if (!root.asJsonObject.has("version")) {
                val metadata = root.asJsonObject.get("metadata") ?: return null
                if (!metadata.isJsonObject || root.asJsonObject.get("pointers")?.isJsonArray != true) return null
                for (capture in metadata.asJsonObject.entrySet()) {
                    if (!capture.value.isJsonObject) return null
                    capture.value.asJsonObject.add("analysis", gson.toJsonTree(FrameAnalysis(version = 1)))
                }
                return gson.fromJson(root, Snapshot::class.java).copy(pages = emptyMap())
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

    private fun replace(body: ByteArray, file: Path, includeChecksum: Boolean) {
        Files.createDirectories(file.parent)
        val temporary = Files.createTempFile(file.parent, "captures-", ".tmp")
        try {
            Files.newOutputStream(temporary).use {
                if (includeChecksum) it.write(checksum(body))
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
