package slanglsp.reflection

import com.intellij.openapi.progress.ProgressIndicator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.util.Arrays
import java.util.HexFormat
import slanglsp.analysis.OffsetRangeIndex
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.sha256

internal data class ReflectionBuildIdentity(
    val system: String,
    val target: String,
    val configuration: String,
    val platform: String,
) {
    private val fields get() = listOf(system, target, configuration, platform)

    fun packName(): String = HexFormat.of().formatHex(sha256(fields.joinToString("\n").encodeToByteArray())) + ".pack"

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

internal fun isReflectionPath(path: String): Boolean =
    path.isNotEmpty() && '\\' !in path && path.getOrNull(1) != ':' && path.none { it < ' ' || it == '\u007f' } &&
        path.split('/').none { it.isEmpty() || it == "." || it == ".." }

private val reflectionGenerationTarget = Regex("jb_slanglsp_reflection_[A-Za-z0-9_]{1,96}")

internal fun isReflectionGenerationTarget(target: String): Boolean = reflectionGenerationTarget.matches(target)

internal enum class ReflectionRelationship { DECLARATION, DERIVED_VALUE }

/**
 * Version 1: build identity, file fingerprints, input IDs, a reverse directory by file ID,
 * and a source directory by path digest. Source records precede reverse records in the body.
 * Both directions use normalized UTF-16 offsets.
 */
internal object ReflectionPack {
    fun directory(buildDirectory: Path): Path = buildDirectory.resolve(".jb-slanglsp/reflection/v1")

    fun path(buildDirectory: Path, identity: ReflectionBuildIdentity): Path =
        directory(buildDirectory).resolve(identity.packName())

    enum class Root { PROJECT, BUILD }

    data class FileKey(val root: Root, val path: String)

    class Snapshot(val file: FileKey, val hash: ByteArray, val editorLength: Int?, val editorHash: ByteArray) {
        val estimatedBytes: Long get() = 192L + 2L * file.path.length
    }

    class Inputs(val snapshots: Set<Snapshot>) {
        val weight = WeightedCache.SharedWeight(128L + snapshots.sumOf { 48L + it.estimatedBytes })
    }

    data class EditorRange(val begin: Int, val end: Int) {
        operator fun contains(offset: Int): Boolean = offset in begin..<end
    }

    data class Destination(val snapshot: Snapshot, val range: EditorRange, val relationship: ReflectionRelationship)
    data class Binding(val source: EditorRange, val destinations: List<Destination>)
    class Shader(val snapshot: Snapshot, val bindings: List<Binding>)

    data class ReverseEntry(val range: EditorRange, val shader: Int, val binding: Int, val destination: Int)
    data class ReverseSection(val file: Snapshot, val start: Long, val length: Int)

    class ReverseRecord(
        private val section: ReverseSection,
        blocks: List<Block>,
        private val smallRecord: ByteBuffer?,
        indicator: ProgressIndicator,
    ) {
        data class Block(val offset: Int, val begin: Int, val end: Int)

        val file get() = section.file
        val estimatedBytes: Long = 256L + 64L * blocks.size + (smallRecord?.capacity() ?: 0) + file.estimatedBytes
        private val ranges = OffsetRangeIndex(blocks, Block::begin, Block::end, indicator::checkCanceled)

        fun at(channel: () -> FileChannel, offset: Int, indicator: ProgressIndicator): List<ReverseEntry> = buildList {
            val buffer by lazy(LazyThreadSafetyMode.NONE) { reverseBuffer(section.length) }
            ranges.anyAt(offset, checkCanceled = indicator::checkCanceled) { block ->
                val data = smallRecord ?: channel().readBlock(
                    buffer, section.start + block.offset, minOf(REVERSE_BLOCK_BYTES, section.length - block.offset),
                )
                for (at in 0..<data.limit() step REVERSE_ENTRY_SIZE) {
                    indicator.checkCanceled()
                    val begin = data.getInt(at)
                    if (begin > offset) break
                    val end = data.getInt(at + 4)
                    if (offset < end) {
                        add(ReverseEntry(
                            EditorRange(begin, end), data.getInt(at + 8), data.getInt(at + 12), data.getInt(at + 16),
                        ))
                    }
                }
                false
            }
        }
    }

    class Index(
        private val entries: ByteBuffer,
        private val files: List<Snapshot>,
        val inputs: Inputs,
        private val reverseSections: Map<FileKey, ReverseSection>,
        val estimatedBytes: Long,
    ) {
        fun reverse(channel: () -> FileChannel, key: FileKey, indicator: ProgressIndicator): ReverseRecord? {
            val section = reverseSections[key] ?: return null
            val editorLength = section.file.editorLength ?: throw InvalidReflectionMetadata()
            val shaderCount = entries.limit() / ENTRY_SIZE
            val buffer = reverseBuffer(section.length)
            var previousBegin = -1
            var previousEnd = 0
            var previousShader = 0
            var previousBinding = 0
            var previousDestination = 0
            val input = channel()
            val blocks = buildList {
                for (offset in 0..<section.length step REVERSE_BLOCK_BYTES) {
                    input.readBlock(buffer, section.start + offset, minOf(REVERSE_BLOCK_BYTES, section.length - offset))
                    var maxEnd = 0
                    for (at in 0..<buffer.limit() step REVERSE_ENTRY_SIZE) {
                        indicator.checkCanceled()
                        val begin = buffer.getInt(at)
                        val end = buffer.getInt(at + 4)
                        val shader = buffer.getInt(at + 8)
                        val binding = buffer.getInt(at + 12)
                        val destination = buffer.getInt(at + 16)
                        requireMetadata(begin in 0..<end && end <= editorLength && shader in 0..<shaderCount &&
                            binding in 0..<MAX_ITEMS_PER_RECORD && destination in 0..<MAX_ITEMS_PER_RECORD)
                        requireMetadata(when {
                            begin != previousBegin -> begin > previousBegin
                            end != previousEnd -> end > previousEnd
                            shader != previousShader -> shader > previousShader
                            binding != previousBinding -> binding > previousBinding
                            else -> destination > previousDestination
                        })
                        previousBegin = begin
                        previousEnd = end
                        previousShader = shader
                        previousBinding = binding
                        previousDestination = destination
                        maxEnd = maxOf(maxEnd, end)
                    }
                    add(ReverseRecord.Block(offset, buffer.getInt(0), maxEnd))
                }
            }
            // Validate every row once, then retain only the ranges needed to find relevant blocks.
            return ReverseRecord(section, blocks, buffer.takeIf { blocks.size == 1 }, indicator)
        }

        fun shader(channel: FileChannel, ordinal: Int, indicator: ProgressIndicator): Shader {
            requireMetadata(ordinal in 0..<entries.limit() / ENTRY_SIZE)
            val at = ordinal * ENTRY_SIZE
            return readShader(channel, at, indicator).also {
                requireMetadata(entries.compareKey(at, pathDigest(it.snapshot.file.path)) == 0)
            }
        }

        fun shaderId(ordinal: Int): String {
            requireMetadata(ordinal in 0..<entries.limit() / ENTRY_SIZE)
            val at = ordinal * ENTRY_SIZE
            return HexFormat.of().formatHex(entries.array(), at, at + DIGEST_SIZE)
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
            var end = 0
            val bindings = List(data.count(MIN_BINDING_BYTES)) {
                indicator.checkCanceled()
                val range = data.range(source)
                requireMetadata(range.begin >= end)
                end = range.end
                val count = data.count(DESTINATION_BYTES)
                requireMetadata(count > 0)
                val seen = if (count > 1) HashSet<Destination>() else null
                Binding(range, List(count) {
                    indicator.checkCanceled()
                    val snapshot = data.file(files)
                    val destination = data.range(snapshot)
                    val relationship = when (data.byte()) {
                        0 -> ReflectionRelationship.DECLARATION
                        1 -> ReflectionRelationship.DERIVED_VALUE
                        else -> throw InvalidReflectionMetadata()
                    }
                    Destination(snapshot, destination, relationship).also { requireMetadata(seen?.add(it) != false) }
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
        val seen = linkedSetOf<Snapshot>()
        repeat(inputCount) {
            indicator.checkCanceled()
            requireMetadata(seen.add(inputIds.file(files)))
        }
        val inputs = Inputs(seen)
        val reverseCount = reader.count(8)
        requireMetadata(reverseCount <= files.size)
        val directory = Reader(reader.buffer(reverseCount * 8))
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
        var previousId = -1L
        val reverse = buildMap {
            repeat(reverseCount) {
                indicator.checkCanceled()
                val id = directory.u32()
                val length = directory.u32()
                requireMetadata(id in (previousId + 1)..<files.size.toLong())
                requireMetadata(length in 1..MAX_INDEX_BYTES && length % REVERSE_ENTRY_SIZE == 0L && length <= size - expected)
                val file = files[id.toInt()]
                requireMetadata(file.editorLength != null)
                put(file.file, ReverseSection(file, expected, length.toInt()))
                previousId = id
                expected += length
            }
        }
        requireMetadata(expected == size)
        // The input table has its own weight because cached shaders can outlive the index.
        val estimatedBytes = 256L + indexSize + 8L * files.size + 128L * reverseCount +
            files.sumOf { if (it in seen) 0L else it.estimatedBytes }
        return Index(entries, files, inputs, reverse, estimatedBytes)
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
            requireMetadata(length.toLong() in 0..remaining)
            val offset = position
            position += length
            val result = if (content != null) {
                content.slice(offset.toInt(), length)
            } else {
                checkNotNull(channel).readBlock(ByteBuffer.allocate(length), offset, length)
            }
            return result.order(ByteOrder.LITTLE_ENDIAN)
        }

        fun bytes(length: Int): ByteArray = ByteArray(length).also { buffer(length).get(it) }

        fun byte(): Int = buffer(1).get().toInt()

        fun u32(): Long {
            val data = content ?: return Integer.toUnsignedLong(buffer(4).int)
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
            val path = path()
            val hash = bytes(DIGEST_SIZE)
            val length = u32()
            val editorHash = bytes(DIGEST_SIZE)
            requireMetadata(length <= Int.MAX_VALUE || length == NO_EDITOR_TEXT && editorHash.all { it == 0.toByte() })
            return Snapshot(FileKey(root, path), hash, length.takeUnless { it == NO_EDITOR_TEXT }?.toInt(), editorHash)
        }

        fun file(files: List<Snapshot>): Snapshot {
            val id = u32()
            requireMetadata(id < files.size)
            return files[id.toInt()]
        }

        fun range(file: Snapshot): EditorRange {
            val begin = u32()
            val end = u32()
            val length = file.editorLength ?: throw InvalidReflectionMetadata()
            requireMetadata(end in (begin + 1)..length.toLong())
            return EditorRange(begin.toInt(), end.toInt())
        }

        private fun encodedText(max: Int): ByteArray {
            val length = u32()
            requireMetadata(length <= max && length <= remaining)
            return bytes(length.toInt())
        }
    }

    private fun ByteBuffer.compareKey(offset: Int, key: ByteArray): Int =
        Arrays.compareUnsigned(array(), offset, offset + DIGEST_SIZE, key, 0, DIGEST_SIZE)

    private fun reverseBuffer(length: Int): ByteBuffer =
        ByteBuffer.allocate(minOf(length, REVERSE_BLOCK_BYTES)).order(ByteOrder.LITTLE_ENDIAN)

    private fun FileChannel.readBlock(buffer: ByteBuffer, offset: Long, length: Int): ByteBuffer {
        buffer.clear()
        buffer.limit(length)
        while (buffer.hasRemaining()) {
            requireMetadata(read(buffer, offset + buffer.position()) > 0)
        }
        return buffer.flip()
    }

    fun shaderId(path: String): String = HexFormat.of().formatHex(pathDigest(path))

    private fun pathDigest(path: String): ByteArray = sha256(path.encodeToByteArray())

    // The marker separates the prerelease byte-offset layout from the editor-offset layout.
    private val MAGIC = "JBSLRPK\u0001".encodeToByteArray()
    private const val NO_EDITOR_TEXT = 0xffff_ffffL
    private const val DIGEST_SIZE = 32
    private const val ENTRY_SIZE = DIGEST_SIZE + 8 + 8
    private const val MIN_RECORD_BYTES = 8L
    private const val MIN_SNAPSHOT_BYTES = 1 + 4 + 1 + DIGEST_SIZE + 4 + DIGEST_SIZE
    private const val RANGE_BYTES = 4 + 4
    private const val REVERSE_ENTRY_SIZE = RANGE_BYTES + 4 + 4 + 4
    private const val REVERSE_BLOCK_BYTES = 256 * REVERSE_ENTRY_SIZE
    private const val DESTINATION_BYTES = 4 + RANGE_BYTES + 1
    private const val MIN_BINDING_BYTES = RANGE_BYTES + 4 + DESTINATION_BYTES
    private const val MAX_INDEX_BYTES = 32L * 1024 * 1024
    private const val MAX_RECORD_BYTES = 16L * 1024 * 1024
    private const val MAX_ITEMS_PER_RECORD = 131_072
}

internal fun decodeMetadataText(bytes: ByteArray): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw InvalidReflectionMetadata()
    }
