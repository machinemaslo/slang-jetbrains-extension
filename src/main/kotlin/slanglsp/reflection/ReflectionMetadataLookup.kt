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
    data class Declaration(
        val path: Path,
        val offset: Int,
        val name: String,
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
    private val records = RevisionCache<RecordKey, ReflectionPack.Shader>(8)
    private val mappings = RevisionCache<MappingKey, ValidatedMapping>(64)
    private val reverseIndexes = RevisionCache<Revision, Map<ReflectionPack.FileKey, List<ReverseBinding>>>(2)

    data class SlangTarget(val file: VirtualFile, val stamp: Long, val offset: Int, val name: String)

    private class ReverseBinding(
        val shader: String,
        val shaderHash: ByteArray,
        val source: ReflectionPack.Declaration,
        val destination: ReflectionPack.Destination,
    )

    fun findSlangTargets(
        workspace: Path,
        configuration: ActiveCppConfiguration,
        cpp: CppLocation,
        indicator: ProgressIndicator,
    ): Result<SlangTarget> = withCurrentBuild(configuration, indicator) { active ->
        reverseLookup(workspace, active, cpp, indicator)
    }

    private fun reverseLookup(
        workspace: Path,
        configuration: ActiveCppConfiguration,
        cpp: CppLocation,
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
        val reverse = reverseIndex(pack, identity, indicator) ?: return Result.Unavailable.NOT_MAPPED
        val files = Validation(projectRoot, buildRoot, indicator)
        val targets = linkedMapOf<SlangTarget, Result.Mapped<CppDeclaration>>()
        var caretByte: Long? = null
        for (binding in keys.flatMap { reverse[it].orEmpty() }) {
            indicator.checkCanceled()
            val destination = binding.destination
            val (outputRoot, outputPath) = files.resolve(destination.snapshot.file)
            val output = files.text(outputRoot, outputPath, destination.snapshot.hash)
            val byteOffset = caretByte ?: output.byteOffset(cpp.offset)?.toLong() ?: return Result.Unavailable.NOT_MAPPED
            caretByte = byteOffset
            if (byteOffset < destination.declaration.offset || byteOffset >= destination.declaration.end) {
                continue
            }

            output.checkIdentifier(destination.declaration)
            val outputLocation = files.location(outputPath, output, output.documentOffset(destination.declaration.offset.toInt()))
            if (outputLocation.file != cpp.file || outputLocation.stamp != cpp.stamp) {
                return Result.Unavailable.STALE
            }

            val sourcePath = projectRoot.path.resolve(binding.shader)
            val source = files.text(projectRoot, sourcePath, binding.shaderHash)
            source.checkIdentifier(binding.source)
            val location = files.location(sourcePath, source, source.documentOffset(binding.source.offset.toInt()))
            val document = runReadActionBlocking { FileDocumentManager.getInstance().getDocument(location.file) }
                ?: return Result.Unavailable.STALE
            val declaration = Declaration(sourcePath, location.offset, binding.source.name, document, location.stamp)
            val verified = when (val forward = lookup(workspace, configuration, declaration, indicator)) {
                is Result.Unavailable -> return forward
                is Result.Mapped -> forward
            }
            if (verified.matches.none { it.location == outputLocation }) {
                return Result.Unavailable.STALE
            }
            targets[SlangTarget(location.file, location.stamp, location.offset, binding.source.name)] = verified
        }
        if (!pack.isCurrent()) {
            return Result.Unavailable.STALE
        }
        if (targets.isEmpty()) {
            return Result.Unavailable.NOT_MAPPED
        }

        return Result.Mapped(
            targets.keys.toList(),
            filesAreCurrent = { pack.isCurrent() && targets.values.all { it.filesAreCurrent() } },
            documentsAreCurrent = { targets.values.all { it.documentsAreCurrent() } },
        )
    }

    private fun reverseIndex(
        pack: Revision,
        identity: ReflectionBuildIdentity,
        indicator: ProgressIndicator,
    ): Map<ReflectionPack.FileKey, List<ReverseBinding>>? {
        reverseIndexes[pack]?.let { return it }
        // Forward lookups still work for large packs; optional reverse discovery must stay bounded.
        if (pack.size > MAX_REVERSE_PACK_BYTES) {
            return null
        }
        val entries = mutableMapOf<ReflectionPack.FileKey, MutableList<ReverseBinding>>()
        FileChannel.open(pack.realPath).use { channel ->
            val index = indexes[pack] ?: ReflectionPack.index(channel, identity, indicator)
            var count = 0
            index.forEachShader(channel, indicator) { path, shader ->
                for (binding in shader.bindings) {
                    for (destination in binding.destinations) {
                        indicator.checkCanceled()
                        requireMetadata(++count <= MAX_REVERSE_BINDINGS)
                        entries.getOrPut(destination.snapshot.file, ::ArrayList)
                            .add(ReverseBinding(path, shader.hash, binding.source, destination))
                    }
                }
            }
        }
        if (!pack.isCurrent()) {
            throw Unavailable(Result.Unavailable.STALE)
        }
        if (pack.cacheable) {
            reverseIndexes.put(pack, entries)
        }
        return entries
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
            val recorded = linkedSetOf<Path>()
            for (path in changed) {
                indicator.checkCanceled()
                if (!path.startsWith(projectRoot.path) || path == projectRoot.path) {
                    continue
                }
                val relative = projectRoot.path.relativize(path).joinToString("/")
                requireMetadata(isReflectionPath(relative))
                val shader = loadRecord(pack, identity, relative, indicator) ?: continue
                if (shader.bindings.isEmpty()) {
                    continue
                }
                affected.add(path)
                recorded.add(path)
                for (input in shader.inputs) {
                    recorded.add(files.resolve(input.file).second)
                }
            }
            if (affected.isEmpty() || !pack.isCurrent()) {
                return null
            }
            return RenameInputs(affected + changed.intersect(recorded), recorded)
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
        declaration: Declaration,
        indicator: ProgressIndicator,
    ): Result<CppDeclaration> = withCurrentBuild(configuration, indicator) { active ->
        lookup(workspace, active, declaration, indicator)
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
        declaration: Declaration,
        indicator: ProgressIndicator,
    ): Result<CppDeclaration> {
        val projectRoot = Root(workspace, Result.Unavailable.MISSING_SHADER)
        val buildRoot = Root(configuration.buildDirectory, Result.Unavailable.MISSING_PACK)
        val sourcePath = declaration.path.toAbsolutePath().normalize()
        if (!sourcePath.startsWith(projectRoot.path) || sourcePath == projectRoot.path) {
            return Result.Unavailable.MISSING_SHADER
        }
        val relative = projectRoot.path.relativize(sourcePath).joinToString("/")
        requireMetadata(isReflectionPath(relative))
        val identity = configuration.reflectionIdentity
        val pack = metadataRevision(buildRoot, identity)
        val key = MappingKey(pack, projectRoot.real, buildRoot.real, sourcePath, declaration.offset, declaration.name)
        val files = Validation(projectRoot, buildRoot, indicator)
        mappings[key]?.let { cached ->
            if (cached.sourceDocument?.get() === declaration.document && cached.sourceStamp == declaration.stamp &&
                declaration.isCurrent() && cached.revisions.all { files.checkRevision(it) } &&
                cached.result.documentsAreCurrent()) {
                return cached.result
            }
        }

        val shader = loadRecord(pack, identity, relative, indicator) ?: return Result.Unavailable.MISSING_SHADER
        val source = files.text(projectRoot, sourcePath, shader.hash)
        if (!runReadActionBlocking {
                val document = declaration.document
                declaration.isCurrent() && (document == null ||
                    (!FileDocumentManager.getInstance().isDocumentUnsaved(document) && document.matches(source.text)))
            }) {
            return Result.Unavailable.STALE
        }
        for (input in shader.inputs) {
            indicator.checkCanceled()
            files.validate(input)
        }
        for (binding in shader.bindings) {
            indicator.checkCanceled()
            source.checkIdentifier(binding.source)
        }
        val byteOffset = source.byteOffset(declaration.offset) ?: return Result.Unavailable.NOT_MAPPED
        val bindingIndex = shader.bindings.binarySearchBy(byteOffset.toLong()) { it.source.offset }
        if (bindingIndex < 0 || shader.bindings[bindingIndex].source.name != declaration.name) {
            return Result.Unavailable.NOT_MAPPED
        }

        val destinations = HashSet<Pair<Path, Long>>()
        val matches = shader.bindings[bindingIndex].destinations.map { destination ->
            indicator.checkCanceled()
            val (root, path) = files.resolve(destination.snapshot.file)
            val text = files.text(root, path, destination.snapshot.hash)
            requireMetadata(destinations.add(text.revision.realPath to destination.declaration.offset))
            text.checkIdentifier(destination.declaration)
            val offset = text.documentOffset(destination.declaration.offset.toInt())
            val location = files.location(path, text, offset)
            CppDeclaration(destination.declaration.name, location)
        }
        val revisions = listOf(pack) + files.revisions
        if (revisions.any { !files.checkRevision(it) }) {
            return Result.Unavailable.STALE
        }
        val fileStamps = runReadActionBlocking { files.documentFiles.associateWith { it.modificationStamp } }
        val sourceDocument = declaration.document?.let(::WeakReference)
        val sourceStamp = declaration.stamp
        val result = Result.Mapped(matches, filesAreCurrent = { revisions.all(Revision::isCurrent) }) {
            runReadActionBlocking {
                val manager = FileDocumentManager.getInstance()
                val sourceIsCurrent = sourceDocument?.get()?.let { it.modificationStamp == sourceStamp } != false
                sourceIsCurrent && fileStamps.all { (file, stamp) ->
                    file.isValid && file.modificationStamp == stamp &&
                        manager.getCachedDocument(file)?.let(manager::isDocumentUnsaved) != true
                } &&
                    matches.all {
                        val location = it.location
                        manager.getCachedDocument(location.file)?.let { doc -> doc.modificationStamp == location.stamp } != false
                    }
            }
        }
        if (!declaration.isCurrent() || !result.documentsAreCurrent()) {
            return Result.Unavailable.STALE
        }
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
    ): ReflectionPack.Shader? {
        val key = RecordKey(pack, relative)
        records[key]?.let { return it }
        val shader = try {
            val cachedIndex = indexes[pack]
            val record = cachedIndex?.find(relative)
            if (cachedIndex != null && record == null) {
                return null
            }
            FileChannel.open(pack.realPath).use { channel ->
                val index = cachedIndex ?: ReflectionPack.index(channel, identity, indicator).also {
                    if (!pack.isCurrent()) {
                        throw Unavailable(Result.Unavailable.STALE)
                    }
                    if (pack.cacheable) {
                        indexes.put(pack, it)
                    }
                }
                (record ?: index.find(relative))?.let { ReflectionPack.shader(channel, it, relative, indicator) }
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

    private class Validation(
        private val project: Root,
        private val build: Root,
        private val indicator: ProgressIndicator,
    ) {
        private val vfs = LocalFileSystem.getInstance()
        private val checked = mutableMapOf<Path, CheckedFile>()
        val documentFiles = linkedSetOf<VirtualFile>()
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

        fun validate(snapshot: ReflectionPack.Snapshot) {
            val (root, path) = resolve(snapshot.file)
            check(root, path, snapshot.hash, needsText = false)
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

        fun location(path: Path, text: CheckedText, offset: Int): CppLocation {
            val file = vfs.findFileByNioFile(path) ?: vfs.refreshAndFindFileByNioFile(path)
                ?: throw Unavailable(Result.Unavailable.STALE)
            documentFiles.add(file)
            fun locate(): CppLocation? = runReadActionBlocking {
                val manager = FileDocumentManager.getInstance()
                val document = manager.getDocument(file) ?: return@runReadActionBlocking null
                if (manager.isDocumentUnsaved(document)) {
                    throw Unavailable(Result.Unavailable.STALE)
                }
                if (!document.matches(text.text)) {
                    return@runReadActionBlocking null
                }
                CppLocation(file, document.modificationStamp, offset, document.getLineNumber(offset) + 1)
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

        fun checkIdentifier(declaration: ReflectionPack.Declaration) {
            requireMetadata(declaration.offset >= bom && declaration.end <= bytes.size)
            val start = declaration.offset.toInt()
            val end = declaration.end.toInt()
            requireMetadata((start == bom || !bytes[start - 1].isIdentifierByte()) &&
                (end == bytes.size || !bytes[end].isIdentifierByte()) &&
                declaration.bytes.indices.all { bytes[start + it] == declaration.bytes[it] })
        }

        fun byteOffset(offset: Int): Int? {
            val (byte, character) = walk { _, character -> character >= offset }
            return byte.takeIf { character == offset }
        }

        fun documentOffset(offset: Int): Int {
            val (byte, character) = walk { byte, _ -> byte >= offset }
            requireMetadata(byte == offset)
            return character
        }

        // The bytes have already been strictly decoded. Count JVM UTF-16 units and normalize line endings, as the IDE does.
        private inline fun walk(stop: (Int, Int) -> Boolean): Pair<Int, Int> {
            var byte = bom
            var character = 0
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
        val result: Result.Mapped<CppDeclaration>,
    )

    private data class RecordKey(val pack: Revision, val path: String)
    private data class MappingKey(
        val pack: Revision,
        val project: Path,
        val build: Path,
        val path: Path,
        val offset: Int,
        val name: String,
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
        const val MAX_REVERSE_PACK_BYTES = 64L * 1024 * 1024
        const val MAX_REVERSE_BINDINGS = 100_000
        const val MAX_TEXT_BYTES = 64L * 1024 * 1024
        const val MAX_VALIDATION_BYTES = 512L * 1024 * 1024
    }
}

private fun Document.matches(text: String): Boolean = StringUtil.equals(immutableCharSequence, text)
