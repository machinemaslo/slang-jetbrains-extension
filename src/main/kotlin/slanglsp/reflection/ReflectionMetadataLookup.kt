package slanglsp.reflection

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/** Reads and validates mappings in an exact reflection pack, without source search or subprocesses. */
@Service(Service.Level.PROJECT)
internal class ReflectionMetadataLookup(private val project: Project) {
    data class SourcePosition(
        val path: Path,
        val offset: Int,
        val document: Document? = null,
        val stamp: Long? = document?.modificationStamp,
    ) {
        fun isCurrent(): Boolean = document?.modificationStamp == stamp
    }

    sealed interface Result<out T> {
        class Mapped<T>(
            val matches: List<T>,
            val filesAreCurrent: () -> Boolean,
            val documentsAreCurrent: () -> Boolean,
        ) : Result<T>

        enum class Unavailable : Result<Nothing> {
            NO_ACTIVE_BUILD,
            MISSING_PACK,
            MISSING_SHADER,
            NOT_MAPPED,
            STALE,
            CONFLICTING,
            BUILD_CHANGED,
        }
    }

    private val indexes = RevisionCache<Revision, ReflectionPack.Index>(4)
    private val records = RevisionCache<RecordKey, IndexedShader>(8)
    private val mappings = RevisionCache<MappingKey, ValidatedMapping>(64)
    private val reverseOutputs = RevisionCache<ReverseKey, ReverseOutput>(8)

    data class SlangTarget(
        val location: ReflectionLocation,
        val name: String,
        val relationship: ReflectionRelationship,
    ) {
        val file get() = location.file
        val offset get() = location.offset
    }

    private data class ReverseBinding(
        val shader: ReflectionPack.Snapshot,
        val binding: ReflectionPack.Binding,
        val destination: ReflectionPack.Destination,
    )

    private data class ReverseKey(val pack: Revision, val files: List<ReflectionPack.FileKey>)
    private data class ReverseOutput(val bindings: List<ReverseBinding>, val inputs: List<ReflectionPack.Snapshot>)

    fun findSlangTargets(
        workspace: Path,
        configuration: ActiveCppConfiguration,
        cpp: ReflectionLocation,
        indicator: ProgressIndicator,
    ): Result<SlangTarget> = withCurrentBuild(configuration, indicator) { active ->
        reverseLookup(workspace, active, cpp, indicator)
    }

    private fun reverseLookup(
        workspace: Path,
        configuration: ActiveCppConfiguration,
        cpp: ReflectionLocation,
        indicator: ProgressIndicator,
    ): Result<SlangTarget> {
        if (!cpp.file.isValid) {
            return Result.Unavailable.STALE
        }

        val projectRoot = Root(workspace, Result.Unavailable.MISSING_SHADER)
        val buildRoot = Root(configuration.buildDirectory, Result.Unavailable.MISSING_PACK)
        val path = cpp.file.toNioPath().toAbsolutePath().normalize()
        val keys = listOf(ReflectionPack.Root.PROJECT to projectRoot, ReflectionPack.Root.BUILD to buildRoot)
            .mapNotNull { (kind, root) ->
                if (path.startsWith(root.path) && path != root.path) {
                    ReflectionPack.FileKey(kind, root.path.relativize(path).joinToString("/"))
                } else {
                    null
                }
            }
        if (keys.isEmpty()) {
            return Result.Unavailable.NOT_MAPPED
        }

        val identity = configuration.reflectionIdentity
        val pack = metadataRevision(buildRoot, identity)
        val reverse = reverseOutput(pack, identity, keys, indicator)
        val files = Validation(projectRoot, buildRoot, indicator)
        val targets = linkedSetOf<SlangTarget>()
        val locations = linkedSetOf<ReflectionLocation>()
        val checkedBindings = hashSetOf<Pair<ReflectionPack.Snapshot, ReflectionPack.ByteRange>>()
        var caretByte: Long? = null
        for ((shader, binding, destination) in reverse.bindings) {
            indicator.checkCanceled()
            val (outputRoot, outputPath) = files.resolve(destination.snapshot.file)
            val output = files.text(outputRoot, outputPath, destination.snapshot.hash)
            val byteOffset = caretByte ?: output.byteOffset(cpp.offset)?.toLong() ?: return Result.Unavailable.NOT_MAPPED
            caretByte = byteOffset
            if (byteOffset !in destination.range) {
                continue
            }

            val outputLocation = files.location(outputPath, output, destination.range)
            if (outputLocation.file != cpp.file || outputLocation.stamp != cpp.stamp) {
                return Result.Unavailable.STALE
            }

            val sourcePath = projectRoot.path.resolve(shader.file.path)
            val source = files.text(projectRoot, sourcePath, shader.hash)
            source.checkIdentifier(binding.source)
            val location = files.location(sourcePath, source, binding.source)
            val name = source.text.substring(location.offset, location.endOffset)
            if (checkedBindings.add(shader to binding.source)) {
                locations.addAll(files.targetsForBinding(binding).map { it.location })
            }
            locations.add(location)
            targets.add(SlangTarget(location, name, destination.relationship))
        }
        if (!pack.isCurrent()) {
            return Result.Unavailable.STALE
        }
        if (targets.isEmpty()) {
            return Result.Unavailable.NOT_MAPPED
        }
        files.validateInputs(reverse.inputs)
        return files.checkedResult(listOf(pack) + files.revisions, targets.toList(), locations)
    }

    private fun reverseOutput(
        pack: Revision,
        identity: ReflectionBuildIdentity,
        keys: List<ReflectionPack.FileKey>,
        indicator: ProgressIndicator,
    ): ReverseOutput {
        val key = ReverseKey(pack, keys)
        reverseOutputs[key]?.let { return it }
        val output = FileChannel.open(pack.realPath).use { channel ->
            val index = loadIndex(pack, channel, identity, indicator)
            if (!index.hasFile(keys)) {
                return@use ReverseOutput(emptyList(), index.inputs)
            }
            val bindings = buildList {
                index.forEachShader(channel, indicator) { shader ->
                    for (binding in shader.bindings) {
                        for (destination in binding.destinations) {
                            indicator.checkCanceled()
                            if (destination.snapshot.file in keys) {
                                add(ReverseBinding(shader.snapshot, binding, destination))
                            }
                        }
                    }
                }
            }
            ReverseOutput(bindings, index.inputs)
        }
        if (!pack.isCurrent()) {
            throw Unavailable(Result.Unavailable.STALE)
        }
        if (pack.cacheable && output.bindings.size <= MAX_CACHED_REVERSE_BINDINGS) {
            reverseOutputs.put(key, output)
        }
        return output
    }

    data class RenameInputs(val affected: Set<Path>, val recorded: Set<Path>)

    /** Identify recorded inputs without requiring the pre-rename source bytes to still match. */
    fun inputsForRename(
        workspace: Path,
        buildDirectory: Path,
        identity: ReflectionBuildIdentity,
        changed: Set<Path>,
        indicator: ProgressIndicator,
    ): RenameInputs? {
        try {
            val projectRoot = Root(workspace, Result.Unavailable.MISSING_SHADER)
            val buildRoot = Root(buildDirectory, Result.Unavailable.MISSING_PACK)
            val pack = metadataRevision(buildRoot, identity)
            val files = Validation(projectRoot, buildRoot, indicator)
            val affected = linkedSetOf<Path>()
            var recordedInputs = emptyList<ReflectionPack.Snapshot>()
            for (path in changed) {
                indicator.checkCanceled()
                if (!path.startsWith(projectRoot.path) || path == projectRoot.path) {
                    continue
                }
                val relative = projectRoot.path.relativize(path).joinToString("/")
                requireMetadata(isReflectionPath(relative))
                val (shader, inputs) = loadRecord(pack, identity, relative, indicator) ?: continue
                if (shader.bindings.none { binding ->
                        binding.destinations.any { it.relationship == ReflectionRelationship.DECLARATION }
                    }) {
                    continue
                }
                affected.add(path)
                recordedInputs = inputs
            }
            if (affected.isEmpty() || !pack.isCurrent()) {
                return null
            }
            val recorded = recordedInputs.mapTo(affected.toMutableSet()) { files.resolve(it.file).second }
            return RenameInputs(changed.intersect(recorded), recorded)
        } catch (_: Unavailable) {
            return null
        } catch (_: InvalidReflectionMetadata) {
            return null
        } catch (_: InvalidPathException) {
            return null
        } catch (_: IOException) {
            return null
        }
    }

    fun find(
        workspace: Path,
        configuration: ActiveCppConfiguration?,
        position: SourcePosition,
        indicator: ProgressIndicator,
    ): Result<CppTarget> = withCurrentBuild(configuration, indicator) { active ->
        lookup(workspace, active, position, indicator)
    }

    private inline fun <T> withCurrentBuild(
        configuration: ActiveCppConfiguration?,
        indicator: ProgressIndicator,
        resolve: (ActiveCppConfiguration) -> Result<T>,
    ): Result<T> {
        if (configuration == null || configuration.targetName.isEmpty()) {
            return Result.Unavailable.NO_ACTIVE_BUILD
        }
        indicator.checkCanceled()
        if (!ActiveCppConfiguration.matchesIdeSelection(project, configuration)) {
            return Result.Unavailable.BUILD_CHANGED
        }

        val result = try {
            resolve(configuration)
        } catch (failure: Unavailable) {
            failure.reason
        } catch (_: InvalidReflectionMetadata) {
            Result.Unavailable.CONFLICTING
        } catch (_: InvalidPathException) {
            Result.Unavailable.CONFLICTING
        } catch (_: IOException) {
            Result.Unavailable.CONFLICTING
        }
        indicator.checkCanceled()
        return if (ActiveCppConfiguration.matchesIdeSelection(project, configuration)) result else Result.Unavailable.BUILD_CHANGED
    }

    private fun lookup(
        workspace: Path,
        configuration: ActiveCppConfiguration,
        position: SourcePosition,
        indicator: ProgressIndicator,
    ): Result<CppTarget> {
        val projectRoot = Root(workspace, Result.Unavailable.MISSING_SHADER)
        val buildRoot = Root(configuration.buildDirectory, Result.Unavailable.MISSING_PACK)
        val sourcePath = position.path.toAbsolutePath().normalize()
        if (!sourcePath.startsWith(projectRoot.path) || sourcePath == projectRoot.path) {
            return Result.Unavailable.MISSING_SHADER
        }
        val relative = projectRoot.path.relativize(sourcePath).joinToString("/")
        requireMetadata(isReflectionPath(relative))
        val identity = configuration.reflectionIdentity
        val pack = metadataRevision(buildRoot, identity)
        val key = MappingKey(pack, projectRoot.real, buildRoot.real, sourcePath, position.offset)
        val files = Validation(projectRoot, buildRoot, indicator)
        mappings[key]?.let { cached ->
            if (cached.sourceDocument?.get() === position.document && cached.sourceStamp == position.stamp &&
                position.isCurrent() && cached.revisions.all { files.checkRevision(it) } &&
                cached.result.documentsAreCurrent()) {
                return cached.result
            }
        }

        val (shader, inputs) = loadRecord(pack, identity, relative, indicator) ?: return Result.Unavailable.MISSING_SHADER
        val source = files.text(projectRoot, sourcePath, shader.snapshot.hash)
        if (!runReadActionBlocking {
                val document = position.document
                position.isCurrent() && (document == null ||
                    (!FileDocumentManager.getInstance().isDocumentUnsaved(document) && document.matches(source.text)))
            }) {
            return Result.Unavailable.STALE
        }
        val byteOffset = source.byteOffset(position.offset)?.toLong() ?: return Result.Unavailable.NOT_MAPPED
        val index = shader.bindings.binarySearchBy(byteOffset) { it.source.begin }
        val binding = shader.bindings.getOrNull(if (index >= 0) index else -index - 2)
        if (binding == null || byteOffset !in binding.source) {
            return Result.Unavailable.NOT_MAPPED
        }
        source.checkIdentifier(binding.source)
        val matches = files.targetsForBinding(binding)
        files.validateInputs(inputs)
        val revisions = listOf(pack) + files.revisions
        val sourceDocument = position.document?.let(::WeakReference)
        val sourceStamp = position.stamp
        val result = files.checkedResult(revisions, matches, matches.map { it.location }, sourceDocument, sourceStamp)
        if (revisions.all(Revision::cacheable)) {
            mappings.put(key, ValidatedMapping(revisions, sourceDocument, sourceStamp, result))
        }
        return result
    }

    private fun metadataRevision(build: Root, identity: ReflectionBuildIdentity): Revision =
        build.revision(ReflectionPack.path(build.path, identity), Result.Unavailable.MISSING_PACK)

    private fun loadRecord(
        pack: Revision,
        identity: ReflectionBuildIdentity,
        relative: String,
        indicator: ProgressIndicator,
    ): IndexedShader? {
        val key = RecordKey(pack, relative)
        records[key]?.let { return it }
        val shader = try {
            FileChannel.open(pack.realPath).use { channel ->
                val index = loadIndex(pack, channel, identity, indicator)
                index.shader(channel, relative, indicator)?.let { IndexedShader(it, index.inputs) }
            }
        } catch (failure: InvalidReflectionMetadata) {
            if (!pack.isCurrent()) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            throw failure
        }
        if (!pack.isCurrent()) {
            throw Unavailable(Result.Unavailable.STALE)
        }
        if (shader != null && pack.cacheable) {
            records.put(key, shader)
        }
        return shader
    }

    private fun loadIndex(
        pack: Revision,
        channel: FileChannel,
        identity: ReflectionBuildIdentity,
        indicator: ProgressIndicator,
    ): ReflectionPack.Index = indexes[pack] ?: ReflectionPack.index(channel, identity, indicator).also {
        if (!pack.isCurrent()) {
            throw Unavailable(Result.Unavailable.STALE)
        }
        if (pack.cacheable) {
            indexes.put(pack, it)
        }
    }

    private class Validation(
        private val project: Root,
        private val build: Root,
        private val indicator: ProgressIndicator,
    ) {
        private val vfs = LocalFileSystem.getInstance()
        private val checked = mutableMapOf<Path, CheckedFile>()
        private val documentFiles = linkedSetOf<VirtualFile>()
        val revisions get() = checked.values.map { it.revision }
        private var bytesRemaining = MAX_VALIDATION_BYTES

        fun checkRevision(file: Revision): Boolean {
            indicator.checkCanceled()
            return file.isCurrent() && checkDocuments(file)
        }

        fun checkDocuments(file: Revision): Boolean {
            val virtual = listOfNotNull(vfs.findFileByNioFile(file.path), vfs.findFileByNioFile(file.realPath)).distinct()
            documentFiles.addAll(virtual)
            return runReadActionBlocking {
                val manager = FileDocumentManager.getInstance()
                virtual.none { manager.getCachedDocument(it)?.let(manager::isDocumentUnsaved) == true }
            }
        }

        fun resolve(file: ReflectionPack.FileKey): Pair<Root, Path> {
            val root = if (file.root == ReflectionPack.Root.PROJECT) project else build
            val path = root.path.resolve(file.path).normalize()
            requireMetadata(path.startsWith(root.path) && path != root.path)
            return root to path
        }

        fun validateInputs(inputs: List<ReflectionPack.Snapshot>) {
            for (input in inputs) {
                indicator.checkCanceled()
                val (root, path) = resolve(input.file)
                check(root, path, input.hash, needsText = false)
            }
        }

        fun targetsForBinding(binding: ReflectionPack.Binding): List<CppTarget> {
            val seen = HashSet<Triple<Path, ReflectionPack.ByteRange, ReflectionRelationship>>()
            return binding.destinations.map { destination ->
                indicator.checkCanceled()
                val (root, path) = resolve(destination.snapshot.file)
                val text = text(root, path, destination.snapshot.hash)
                requireMetadata(seen.add(Triple(text.revision.realPath, destination.range, destination.relationship)))
                if (destination.relationship == ReflectionRelationship.DECLARATION) {
                    text.checkIdentifier(destination.range)
                }
                val location = location(path, text, destination.range)
                val label = if (destination.relationship == ReflectionRelationship.DERIVED_VALUE) {
                    val end = minOf(location.endOffset, location.offset + 80)
                    val snippet = text.text.substring(location.offset, end)
                    if (end < location.endOffset || '\n' in snippet) "" else snippet.replace(WHITESPACE, " ").trim()
                } else {
                    text.text.substring(location.offset, location.endOffset)
                }
                CppTarget(label, location, destination.relationship)
            }
        }

        fun <T> checkedResult(
            revisions: List<Revision>,
            matches: List<T>,
            locations: Collection<ReflectionLocation>,
            sourceDocument: WeakReference<Document>? = null,
            sourceStamp: Long? = null,
        ): Result.Mapped<T> {
            if (revisions.any { !checkRevision(it) }) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            val fileStamps = runReadActionBlocking { documentFiles.associateWith { it.modificationStamp } }
            val result = Result.Mapped(matches, filesAreCurrent = { revisions.all(Revision::isCurrent) }) {
                runReadActionBlocking {
                    val manager = FileDocumentManager.getInstance()
                    val sourceIsCurrent = sourceDocument?.get()?.let { it.modificationStamp == sourceStamp } != false
                    sourceIsCurrent && fileStamps.all { (file, stamp) ->
                        file.isValid && file.modificationStamp == stamp &&
                            manager.getCachedDocument(file)?.let(manager::isDocumentUnsaved) != true
                    } && locations.all { location ->
                        manager.getCachedDocument(location.file)?.let { it.modificationStamp == location.stamp } != false
                    }
                }
            }
            if (!result.documentsAreCurrent()) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            return result
        }

        fun text(root: Root, path: Path, hash: ByteArray): CheckedText =
            checkNotNull(check(root, path, hash, needsText = true).text)

        private fun check(root: Root, path: Path, hash: ByteArray, needsText: Boolean): CheckedFile {
            val prior = checked[path]
            if (prior != null) {
                requireMetadata(prior.revision.realPath.startsWith(root.real))
                requireMetadata(prior.hash.contentEquals(hash))
                if (!needsText || prior.text != null) {
                    return prior
                }
            }
            val revision = root.revision(path, Result.Unavailable.STALE)
            if (!checkDocuments(revision)) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            requireMetadata(revision.size <= bytesRemaining && (!needsText || revision.size <= MAX_TEXT_BYTES))
            bytesRemaining -= revision.size
            val bytes = if (needsText) ByteArray(revision.size.toInt()) else null
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                Files.newInputStream(revision.realPath).use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    var offset = 0L
                    while (true) {
                        indicator.checkCanceled()
                        val length = stream.read(buffer)
                        if (length == -1) {
                            break
                        }
                        if (length > revision.size - offset) {
                            throw Unavailable(Result.Unavailable.STALE)
                        }
                        digest.update(buffer, 0, length)
                        bytes?.let { buffer.copyInto(it, offset.toInt(), 0, length) }
                        offset += length
                    }
                    if (offset != revision.size) {
                        throw Unavailable(Result.Unavailable.STALE)
                    }
                }
            } catch (_: IOException) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            if (!digest.digest().contentEquals(hash) || !revision.isCurrent()) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            return CheckedFile(revision, hash, bytes?.let { CheckedText(revision, it) }).also { checked[path] = it }
        }

        fun location(path: Path, text: CheckedText, range: ReflectionPack.ByteRange): ReflectionLocation {
            val (offset, end) = text.offsets(range)
            val file = vfs.findFileByNioFile(path) ?: vfs.refreshAndFindFileByNioFile(path)
                ?: throw Unavailable(Result.Unavailable.STALE)
            documentFiles.add(file)
            fun locate(): ReflectionLocation? = runReadActionBlocking {
                val manager = FileDocumentManager.getInstance()
                val document = manager.getDocument(file) ?: return@runReadActionBlocking null
                if (manager.isDocumentUnsaved(document)) {
                    throw Unavailable(Result.Unavailable.STALE)
                }
                if (!document.matches(text.text)) {
                    return@runReadActionBlocking null
                }
                ReflectionLocation(file, document.modificationStamp, offset, document.getLineNumber(offset) + 1, end)
            }
            locate()?.let { return it }
            file.refresh(false, false)
            return locate() ?: throw Unavailable(Result.Unavailable.STALE)
        }
    }

    private class CheckedFile(val revision: Revision, val hash: ByteArray, val text: CheckedText?)

    private class CheckedText(val revision: Revision, private val bytes: ByteArray) {
        private val bom = if (bytes.size >= 3 && bytes[0] == 0xef.toByte() &&
            bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()) 3 else 0
        val text = StringUtil.convertLineSeparators(decodeMetadataText(bytes, bom))

        fun checkIdentifier(range: ReflectionPack.ByteRange) {
            requireMetadata(range.begin >= bom && range.end <= bytes.size)
            val start = range.begin.toInt()
            val end = range.end.toInt()
            requireMetadata(bytes[start].isIdentifierStart() && (start == bom || !bytes[start - 1].isIdentifierByte()) &&
                (end == bytes.size || !bytes[end].isIdentifierByte()) &&
                (start until end).all { bytes[it].isIdentifierByte() })
        }

        fun offsets(range: ReflectionPack.ByteRange): Pair<Int, Int> {
            requireMetadata(range.begin >= bom && range.end <= bytes.size)
            val (start, offset) = walk { byte, _ -> byte >= range.begin }
            val (end, endOffset) = walk(start, offset) { byte, _ -> byte >= range.end }
            requireMetadata(start.toLong() == range.begin && end.toLong() == range.end)
            return offset to endOffset
        }

        fun byteOffset(offset: Int): Int? {
            val (byte, character) = walk { _, character -> character >= offset }
            return byte.takeIf { character == offset }
        }

        // The bytes have already been strictly decoded. Count JVM UTF-16 units and normalize line endings, as the IDE does.
        private inline fun walk(
            fromByte: Int = bom,
            fromCharacter: Int = 0,
            stop: (Int, Int) -> Boolean,
        ): Pair<Int, Int> {
            var byte = fromByte
            var character = fromCharacter
            while (byte < bytes.size && !stop(byte, character)) {
                val value = bytes[byte].toInt() and 0xff
                byte += when {
                    value == '\r'.code && bytes.getOrNull(byte + 1) == '\n'.code.toByte() -> 2
                    value < 0x80 -> 1
                    value < 0xe0 -> 2
                    value < 0xf0 -> 3
                    else -> 4
                }
                character += if (value >= 0xf0) 2 else 1
            }
            return byte to character
        }
    }

    private class Root(directory: Path, unavailable: Result.Unavailable) {
        val path: Path = directory.toAbsolutePath().normalize()
        val real: Path = try {
            path.toRealPath()
        } catch (_: NoSuchFileException) {
            throw Unavailable(unavailable)
        }

        fun revision(path: Path, missing: Result.Unavailable): Revision = try {
            Revision.read(path).also { requireMetadata(it.realPath.startsWith(real)) }
        } catch (_: NoSuchFileException) {
            throw Unavailable(missing)
        }
    }

    private data class Revision(
        val path: Path,
        val realPath: Path,
        val size: Long,
        val modified: FileTime,
        val created: FileTime,
        val fileKey: Any?,
        val changeTime: FileTime?,
    ) {
        val cacheable: Boolean get() = fileKey != null

        fun isCurrent(): Boolean = try {
            read(path) == this
        } catch (_: IOException) {
            false
        } catch (_: InvalidReflectionMetadata) {
            false
        }

        companion object {
            fun read(path: Path): Revision {
                val real = path.toRealPath()
                if ("unix" in real.fileSystem.supportedFileAttributeViews()) {
                    val info = Files.readAttributes(real, "unix:isRegularFile,size,lastModifiedTime,creationTime,fileKey,ctime")
                    requireMetadata(info["isRegularFile"] == true)
                    return Revision(
                        path = path,
                        realPath = real,
                        size = info.getValue("size") as Long,
                        modified = info.getValue("lastModifiedTime") as FileTime,
                        created = info.getValue("creationTime") as FileTime,
                        fileKey = info["fileKey"],
                        changeTime = info["ctime"] as FileTime?,
                    )
                }
                val info = Files.readAttributes(real, BasicFileAttributes::class.java)
                requireMetadata(info.isRegularFile)
                return Revision(path, real, info.size(), info.lastModifiedTime(), info.creationTime(), info.fileKey(), null)
            }
        }
    }

    private data class ValidatedMapping(
        val revisions: List<Revision>,
        val sourceDocument: WeakReference<Document>?,
        val sourceStamp: Long?,
        val result: Result.Mapped<CppTarget>,
    )

    private data class RecordKey(val pack: Revision, val path: String)
    private data class IndexedShader(val shader: ReflectionPack.Shader, val inputs: List<ReflectionPack.Snapshot>)
    private data class MappingKey(
        val pack: Revision,
        val project: Path,
        val build: Path,
        val path: Path,
        val offset: Int,
    )

    private class RevisionCache<K, V>(private val limit: Int) {
        private val values = LinkedHashMap<K, V>(limit, 0.75f, true)

        @Synchronized
        operator fun get(key: K): V? = values[key]

        @Synchronized
        fun put(key: K, value: V) {
            values[key] = value
            if (values.size > limit) {
                values.remove(values.keys.first())
            }
        }
    }

    private class Unavailable(val reason: Result.Unavailable) : Exception()

    private companion object {
        val WHITESPACE = Regex("\\s+")
        const val MAX_CACHED_REVERSE_BINDINGS = 100_000
        const val MAX_TEXT_BYTES = 64L * 1024 * 1024
        const val MAX_VALIDATION_BYTES = 512L * 1024 * 1024
    }
}

private fun Document.matches(text: String): Boolean = StringUtil.equals(immutableCharSequence, text)
