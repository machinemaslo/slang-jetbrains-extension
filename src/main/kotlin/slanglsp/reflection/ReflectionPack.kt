package slanglsp.reflection

import com.intellij.openapi.progress.ProgressIndicator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Arrays
import java.util.HexFormat

internal data class ReflectionBuildIdentity(
    val system: String,
    val target: String,
    val configuration: String,
    val platform: String,
) {
    private val fields get() = listOf(system, target, configuration, platform)

    fun packName(): String = HexFormat.of().formatHex(reflectionDigest(fields.joinToString("\n").encodeToByteArray())) + ".pack"

    fun verify(reader: ReflectionPack.Reader) {
        for (expected in fields) {
            requireMetadata(reader.text(MAX_IDENTITY_FIELD) == expected)
        }
    }

    private companion object {
        const val MAX_IDENTITY_FIELD = 64 * 1024
    }
}

internal class InvalidReflectionMetadata : Exception()

internal fun requireMetadata(condition: Boolean) {
    if (!condition) {
        throw InvalidReflectionMetadata()
    }
}

internal fun reflectionDigest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun isReflectionPath(path: String): Boolean =
    path.isNotEmpty() && '\\' !in path && path.getOrNull(1) != ':' && path.none { it < ' ' || it == '\u007f' } &&
        path.split('/').none { it.isEmpty() || it == "." || it == ".." }

internal enum class ReflectionRelationship { DECLARATION, DERIVED_VALUE }

/**
 * Version 1: build identity, a shared file snapshot table, input IDs, and a
 * path-digest index into source records. Each record stores an origin file ID
 * and its ordered declaration ranges, each linked to one or more output ranges.
 */
internal object ReflectionPack {
    fun directory(buildDirectory: Path): Path = buildDirectory.resolve(".jb-slanglsp/reflection/v1")

    fun path(buildDirectory: Path, identity: ReflectionBuildIdentity): Path =
        directory(buildDirectory).resolve(identity.packName())

    enum class Root { PROJECT, BUILD }

    data class FileKey(val root: Root, val path: String)
    class Snapshot(val file: FileKey, val hash: ByteArray)
    data class ByteRange(val begin: Long, val end: Long) {
        operator fun contains(offset: Long): Boolean = offset >= begin && offset < end
    }
    data class Destination(val snapshot: Snapshot, val range: ByteRange, val relationship: ReflectionRelationship)
    data class Binding(val source: ByteRange, val destinations: List<Destination>)
    class Shader(val snapshot: Snapshot, val bindings: List<Binding>)

    class Index(private val entries: ByteBuffer, private val files: List<Snapshot>, val inputs: List<Snapshot>) {
        fun hasFile(keys: List<FileKey>): Boolean = files.any { it.file in keys }

        fun forEachShader(channel: FileChannel, indicator: ProgressIndicator, consumer: (Shader) -> Unit) {
            for (at in 0 until entries.limit() step ENTRY_SIZE) {
                indicator.checkCanceled()
                val shader = readShader(channel, at, indicator)
                requireMetadata(entries.compareKey(at, pathDigest(shader.snapshot.file.path)) == 0)
                consumer(shader)
            }
        }

        fun shader(channel: FileChannel, path: String, indicator: ProgressIndicator): Shader? {
            val key = pathDigest(path)
            var low = 0
            var high = entries.limit() / ENTRY_SIZE - 1
            while (low <= high) {
                val middle = low + (high - low) / 2
                val at = middle * ENTRY_SIZE
                val order = entries.compareKey(at, key)
                when {
                    order < 0 -> low = middle + 1
                    order == 0 -> return readShader(channel, at, indicator).also {
                        requireMetadata(it.snapshot.file.path == path)
                    }
                    else -> high = middle - 1
                }
            }
            return null
        }

        private fun readShader(channel: FileChannel, at: Int, indicator: ProgressIndicator): Shader {
            val start = entries.getLong(at + DIGEST_SIZE)
            val size = entries.getLong(at + DIGEST_SIZE + 8).toInt()
            val data = Reader(Reader(channel, start, channel.size()).buffer(size))
            val source = data.file(files)
            requireMetadata(source.file.root == Root.PROJECT)
            var end = 0L
            val bindings = List(data.count(MIN_BINDING_BYTES)) {
                indicator.checkCanceled()
                val range = data.range()
                requireMetadata(range.begin >= end)
                end = range.end
                val count = data.count(DESTINATION_BYTES)
                requireMetadata(count > 0)
                val seen = HashSet<Destination>()
                Binding(range, List(count) {
                    indicator.checkCanceled()
                    val snapshot = data.file(files)
                    val destination = data.range()
                    val relationship = when (data.byte()) {
                        0 -> ReflectionRelationship.DECLARATION
                        1 -> ReflectionRelationship.DERIVED_VALUE
                        else -> throw InvalidReflectionMetadata()
                    }
                    Destination(snapshot, destination, relationship).also { requireMetadata(seen.add(it)) }
                })
            }
            requireMetadata(data.remaining == 0L)
            return Shader(source, bindings)
        }
    }

    fun index(channel: FileChannel, identity: ReflectionBuildIdentity, indicator: ProgressIndicator): Index {
        val size = channel.size()
        val reader = Reader(channel, size = size)
        requireMetadata(reader.bytes(8).contentEquals(MAGIC))
        requireMetadata(reader.u32() == 1L)
        val count = reader.u32()
        val indexSize = count * ENTRY_SIZE
        identity.verify(reader)
        val tableSize = reader.u32()
        requireMetadata(tableSize in 4..MAX_INDEX_BYTES && tableSize <= reader.remaining)
        val table = Reader(reader.buffer(tableSize.toInt()))
        val keys = HashSet<FileKey>()
        val files = List(table.count(MIN_SNAPSHOT_BYTES)) {
            indicator.checkCanceled()
            table.snapshot().also { requireMetadata(keys.add(it.file)) }
        }
        requireMetadata(table.remaining == 0L)
        val inputCount = reader.count(4)
        val inputIds = Reader(reader.buffer(inputCount * 4))
        val seen = HashSet<Snapshot>()
        val inputs = List(inputCount) {
            indicator.checkCanceled()
            inputIds.file(files).also { requireMetadata(seen.add(it)) }
        }
        requireMetadata(indexSize <= MAX_INDEX_BYTES && indexSize <= size - reader.position)
        val entries = reader.buffer(indexSize.toInt())
        var expected = reader.position
        val key = ByteArray(DIGEST_SIZE)
        for (at in 0 until entries.limit() step ENTRY_SIZE) {
            indicator.checkCanceled()
            if (at != 0) {
                requireMetadata(entries.compareKey(at, key) > 0)
            }
            entries.get(at, key)
            val start = entries.getLong(at + DIGEST_SIZE)
            val length = entries.getLong(at + DIGEST_SIZE + 8)
            requireMetadata(start == expected && length in MIN_RECORD_BYTES..MAX_RECORD_BYTES && length <= size - start)
            expected += length
        }
        requireMetadata(expected == size)
        return Index(entries, files, inputs)
    }

    class Reader private constructor(
        private val channel: FileChannel?,
        private val content: ByteBuffer?,
        start: Long,
        private val size: Long,
    ) {
        constructor(channel: FileChannel, start: Long = 0, size: Long) : this(channel, null, start, size)
        constructor(content: ByteBuffer) : this(null, content, 0, content.limit().toLong())

        var position = start
            private set
        val remaining get() = size - position

        fun buffer(length: Int): ByteBuffer {
            requireMetadata(length >= 0 && length.toLong() <= remaining)
            val offset = position
            position += length
            val result = if (content != null) {
                content.slice(offset.toInt(), length)
            } else {
                ByteBuffer.allocate(length).also { target ->
                    val file = checkNotNull(channel)
                    while (target.hasRemaining()) {
                        requireMetadata(file.read(target, offset + target.position()) > 0)
                    }
                    target.flip()
                }
            }
            return result.order(ByteOrder.LITTLE_ENDIAN)
        }

        fun bytes(length: Int): ByteArray = ByteArray(length).also { buffer(length).get(it) }

        fun byte(): Int = buffer(1).get().toInt()

        fun u32(): Long {
            val data = content
            if (data == null) {
                return Integer.toUnsignedLong(buffer(4).int)
            }
            requireMetadata(remaining >= 4)
            val value = data.getInt(position.toInt())
            position += 4
            return Integer.toUnsignedLong(value)
        }

        fun text(max: Int = MAX_RECORD_BYTES.toInt()): String = decodeMetadataText(encodedText(max))

        fun path(): String = text().also { requireMetadata(isReflectionPath(it)) }

        fun count(minItemBytes: Int): Int {
            val count = u32()
            requireMetadata(count <= remaining / minItemBytes && count <= MAX_ITEMS_PER_RECORD)
            return count.toInt()
        }

        fun snapshot(): Snapshot {
            val root = when (byte()) {
                0 -> Root.PROJECT
                1 -> Root.BUILD
                else -> throw InvalidReflectionMetadata()
            }
            return Snapshot(FileKey(root, path()), bytes(DIGEST_SIZE))
        }

        fun file(files: List<Snapshot>): Snapshot {
            val id = u32()
            requireMetadata(id < files.size)
            return files[id.toInt()]
        }

        fun range(): ByteRange {
            val encoded = buffer(16)
            val begin = encoded.long
            val end = encoded.long
            requireMetadata(begin >= 0 && begin < end)
            return ByteRange(begin, end)
        }

        private fun encodedText(max: Int): ByteArray {
            val length = u32()
            requireMetadata(length <= max && length <= remaining)
            return bytes(length.toInt())
        }
    }

    private fun ByteBuffer.compareKey(offset: Int, key: ByteArray): Int =
        Arrays.compareUnsigned(array(), offset, offset + DIGEST_SIZE, key, 0, DIGEST_SIZE)

    private fun pathDigest(path: String): ByteArray = reflectionDigest(path.encodeToByteArray())

    private val MAGIC = "JBSLRPK\u0000".encodeToByteArray()
    private const val DIGEST_SIZE = 32
    private const val ENTRY_SIZE = DIGEST_SIZE + 8 + 8
    private const val MIN_RECORD_BYTES = 8L
    private const val MIN_SNAPSHOT_BYTES = 1 + 4 + 1 + DIGEST_SIZE
    private const val DESTINATION_BYTES = 4 + 16 + 1
    private const val MIN_BINDING_BYTES = 16 + 4 + DESTINATION_BYTES
    private const val MAX_INDEX_BYTES = 32L * 1024 * 1024
    private const val MAX_RECORD_BYTES = 16L * 1024 * 1024
    private const val MAX_ITEMS_PER_RECORD = 131_072
}

internal fun decodeMetadataText(bytes: ByteArray, start: Int = 0): String =
    try {
        bytes.decodeToString(startIndex = start, throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw InvalidReflectionMetadata()
    }

internal fun Byte.isIdentifierStart(): Boolean = this < 0 || toInt() in 'a'.code..'z'.code ||
    toInt() in 'A'.code..'Z'.code || toInt() == '_'.code

internal fun Byte.isIdentifierByte(): Boolean = isIdentifierStart() || toInt() in '0'.code..'9'.code
