package slanglsp.reflection

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.WeakHashMap
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.utf8Sha256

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
            private val checkDocuments: (Set<VirtualFile>) -> Boolean,
        ) : Result<T> {
            fun documentsAreCurrent(additionalFiles: Set<VirtualFile> = emptySet()): Boolean =
                checkDocuments(additionalFiles)
        }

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

    private val parsed = WeightedCache<PackKey<*>, Any>(PARSED_PACK_BYTES)
    private val packGenerations = WeightedCache<Path, Revision>(PACK_GENERATION_BYTES, MAX_PACK_GENERATIONS)
    @Volatile private var lastMapping: ValidatedMapping? = null
    private val diskHashes = WeightedCache<Revision, ByteArray>(DISK_DIGEST_BYTES)
    private val editorHashes = WeakHashMap<Document, EditorHash>()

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

    private data class ReverseOutput(
        val bindings: List<ReverseBinding>,
        val outputs: List<ReflectionPack.Snapshot>,
        val inputs: Set<ReflectionPack.Snapshot>,
    )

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
        val reverse = reverseOutput(pack, identity, keys, cpp.offset, indicator)
        val files = Validation(projectRoot, buildRoot, indicator)
        files.validateFiles(reverse.outputs)
        val targets = linkedSetOf<SlangTarget>()
        val sourceSites =
            mutableMapOf<Pair<ReflectionPack.Snapshot, ReflectionPack.EditorRange>, Pair<ReflectionLocation, String>>()
        for ((shader, binding, destination) in reverse.bindings) {
            indicator.checkCanceled()
            val output = files.text(destination.snapshot)
            if (!output.isBoundary(cpp.offset)) {
                return Result.Unavailable.NOT_MAPPED
            }
            if (output.file != cpp.file || output.stamp != cpp.stamp) {
                return Result.Unavailable.STALE
            }

            val (location, name) = sourceSites.getOrPut(shader to binding.source) {
                val source = files.text(shader)
                source.checkIdentifier(binding.source)
                val location = files.location(source, binding.source)
                val name = source.text.subSequence(location.offset, location.endOffset).toString()
                files.validateDestinations(binding)
                location to name
            }
            targets.add(SlangTarget(location, name, destination.relationship))
        }
        if (!pack.isCurrent()) {
            return Result.Unavailable.STALE
        }
        if (targets.isEmpty()) {
            return Result.Unavailable.NOT_MAPPED
        }
        files.validateFiles(reverse.inputs)
        return files.checkedResult(listOf(pack) + files.revisions, targets.toList())
    }

    private fun reverseOutput(
        pack: Revision,
        identity: ReflectionBuildIdentity,
        keys: List<ReflectionPack.FileKey>,
        offset: Int,
        indicator: ProgressIndicator,
    ): ReverseOutput {
        val channel = lazy(LazyThreadSafetyMode.NONE) { FileChannel.open(pack.realPath) }
        val readChannel = { channel.value }
        val output = try {
            val index = loadIndex(pack, identity, indicator, readChannel)
            val records = keys.mapNotNull { file ->
                val key = PackKey.Reverse(pack, file)
                cached(key) ?: index.reverse(readChannel, file, indicator)?.also { record ->
                    remember(key, record, record.estimatedBytes)
                }
            }
            val matches = records.flatMap { record -> record.at(readChannel, offset, indicator).map { record.file to it } }
                .sortedWith(compareBy({ it.second.shader }, { it.second.binding }, { it.second.destination }))
            val shaders = mutableMapOf<Int, ReflectionPack.Shader>()
            val bindings = matches.map { (file, entry) ->
                indicator.checkCanceled()
                val shader = shaders.getOrPut(entry.shader) {
                    val key = PackKey.Shader(pack, index.shaderId(entry.shader))
                    val record = shaderRecord(key, indicator) {
                        IndexedShader(index.shader(readChannel(), entry.shader, indicator), index.inputs)
                    }
                    checkNotNull(record).shader
                }
                val binding = shader.bindings.getOrNull(entry.binding) ?: throw InvalidReflectionMetadata()
                val destination = binding.destinations.getOrNull(entry.destination) ?: throw InvalidReflectionMetadata()
                requireMetadata(destination.snapshot.file == file.file && destination.range == entry.range)
                ReverseBinding(shader.snapshot, binding, destination)
            }
            ReverseOutput(bindings, records.map { it.file }, index.inputs.snapshots)
        } finally {
            if (channel.isInitialized()) channel.value.close()
        }
        if (!pack.isCurrent()) {
            throw Unavailable(Result.Unavailable.STALE)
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
            var recordedInputs = emptySet<ReflectionPack.Snapshot>()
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
                recordedInputs = inputs.snapshots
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
        lastMapping?.takeIf { it.key == key }?.let { cached ->
            if (cached.sourceDocument?.get() === position.document && cached.sourceStamp == position.stamp &&
                position.isCurrent() && files.isCurrent(cached.revisions, cached.result)) {
                return cached.result
            }
        }

        val (shader, inputs) = loadRecord(pack, identity, relative, indicator) ?: return Result.Unavailable.MISSING_SHADER
        val source = files.text(shader.snapshot)
        val document = position.document
        if (document != null && (document !== source.document || position.stamp != source.stamp)) {
            return Result.Unavailable.STALE
        }
        if (!source.isBoundary(position.offset)) {
            return Result.Unavailable.NOT_MAPPED
        }
        val index = shader.bindings.binarySearchBy(position.offset) { it.source.begin }
        val binding = shader.bindings.getOrNull(if (index >= 0) index else -index - 2)
        if (binding == null || position.offset !in binding.source) {
            return Result.Unavailable.NOT_MAPPED
        }
        source.checkIdentifier(binding.source)
        val matches = files.targetsForBinding(binding)
        files.validateFiles(inputs.snapshots)
        val revisions = listOf(pack) + files.revisions
        val result = files.checkedResult(revisions, matches)
        // A repeated lookup at the same caret benefits from reuse. Other offsets share the parsed
        // records and digests without retaining a separate dependency snapshot for every result.
        val estimatedBytes = 512L * revisions.size + matches.sumOf { 128L + 2L * it.text.length }
        if (estimatedBytes <= VALIDATED_MAPPING_BYTES && revisions.all(Revision::cacheable)) {
            synchronized(parsed) {
                if (packGenerations[pack.path] == pack) {
                    lastMapping = ValidatedMapping(key, revisions, document?.let(::WeakReference), position.stamp, result)
                }
            }
        }
        return result
    }

    private fun metadataRevision(build: Root, identity: ReflectionBuildIdentity): Revision {
        val pack = build.revision(ReflectionPack.path(build.path, identity), Result.Unavailable.MISSING_PACK)
        synchronized(parsed) {
            if (packGenerations[pack.path] != pack) {
                // An older reader may get here after another lookup observed a replacement.
                if (!pack.isCurrent()) throw Unavailable(Result.Unavailable.STALE)
                parsed.removeKeysMatching { it.pack.path == pack.path && it.pack != pack }
                if (lastMapping?.key?.pack?.let { it.path == pack.path && it != pack } == true) {
                    lastMapping = null
                }
                val bytes = 384L + 2L * (pack.path.toString().length + pack.realPath.toString().length)
                packGenerations.put(pack.path, pack, bytes)
            }
        }
        return pack
    }

    private fun loadRecord(
        pack: Revision,
        identity: ReflectionBuildIdentity,
        relative: String,
        indicator: ProgressIndicator,
    ): IndexedShader? {
        val key = PackKey.Shader(pack, ReflectionPack.shaderId(relative))
        val record = shaderRecord(key, indicator) {
            FileChannel.open(pack.realPath).use { channel ->
                val index = loadIndex(pack, identity, indicator) { channel }
                index.shader(channel, relative, indicator)?.let { IndexedShader(it, index.inputs) }
            }
        }
        requireMetadata(record == null || record.shader.snapshot.file.path == relative)
        return record
    }

    private fun loadIndex(
        pack: Revision,
        identity: ReflectionBuildIdentity,
        indicator: ProgressIndicator,
        channel: () -> FileChannel,
    ): ReflectionPack.Index {
        val key = PackKey.Index(pack)
        return cached(key) ?: ReflectionPack.index(channel(), identity, indicator).also { index ->
            if (!pack.isCurrent()) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            remember(key, index, index.estimatedBytes, index.inputs.weight)
        }
    }

    private fun shaderRecord(
        key: PackKey.Shader,
        indicator: ProgressIndicator,
        load: () -> IndexedShader?,
    ): IndexedShader? {
        cached(key)?.let { return it }
        val record = try {
            load()
        } catch (failure: InvalidReflectionMetadata) {
            if (!key.pack.isCurrent()) throw Unavailable(Result.Unavailable.STALE)
            throw failure
        }
        if (!key.pack.isCurrent()) throw Unavailable(Result.Unavailable.STALE)
        if (record != null && key.pack.cacheable) {
            remember(key, record, record.estimatedBytes(indicator), record.inputs.weight)
        }
        return record
    }

    @Suppress("UNCHECKED_CAST") // Every key fixes the type accepted by remember().
    private fun <T : Any> cached(key: PackKey<T>): T? = parsed[key] as T?

    private fun <T : Any> remember(
        key: PackKey<T>, data: T, estimatedBytes: Long, shared: WeightedCache.SharedWeight? = null,
    ) {
        val pack = key.pack
        if (pack.cacheable) {
            synchronized(parsed) {
                if (packGenerations[pack.path] == pack) {
                    parsed.put(key, data, estimatedBytes, shared)
                }
            }
        }
    }

    private inner class Validation(
        private val project: Root,
        private val build: Root,
        private val indicator: ProgressIndicator,
    ) {
        private val vfs = LocalFileSystem.getInstance()
        private val checked = mutableMapOf<Path, CheckedFile>()
        private val texts = mutableMapOf<Path, CheckedText>()
        private val documentFiles = linkedSetOf<VirtualFile>()
        private val hashBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(64 * 1024) }
        private val fileDigest by lazy(LazyThreadSafetyMode.NONE) { MessageDigest.getInstance("SHA-256") }
        val revisions get() = checked.values.map { it.revision }
        private var bytesRemaining = MAX_VALIDATION_BYTES

        fun isCurrent(revisions: List<Revision>, result: Result.Mapped<*>): Boolean =
            observeRevisions(revisions) && result.documentsAreCurrent(documentFiles)

        private fun observeRevisions(revisions: List<Revision>): Boolean {
            for (file in revisions) {
                indicator.checkCanceled()
                if (!file.isCurrent()) return false

                documentFiles.addAll(virtualFiles(file))
            }
            return true
        }

        private fun virtualFiles(file: Revision): List<VirtualFile> = buildList(2) {
            vfs.findFileByNioFile(file.path)?.let(::add)
            if (file.realPath != file.path) vfs.findFileByNioFile(file.realPath)?.let(::add)
        }

        private fun checkDocuments(file: Revision): Boolean {
            val virtual = virtualFiles(file)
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

        fun validateFiles(snapshots: Collection<ReflectionPack.Snapshot>) {
            for (snapshot in snapshots) {
                indicator.checkCanceled()
                val (root, path) = resolve(snapshot.file)
                check(root, path, snapshot.hash)
            }
        }

        fun validateDestinations(binding: ReflectionPack.Binding) {
            forEachCheckedDestination(binding) { _, _ -> }
        }

        private inline fun forEachCheckedDestination(
            binding: ReflectionPack.Binding,
            consume: (ReflectionPack.Destination, CheckedText) -> Unit,
        ) {
            val seen = HashSet<Triple<Path, ReflectionPack.EditorRange, ReflectionRelationship>>()
            for (destination in binding.destinations) {
                indicator.checkCanceled()
                val text = text(destination.snapshot)
                requireMetadata(seen.add(Triple(text.revision.realPath, destination.range, destination.relationship)))
                if (destination.relationship == ReflectionRelationship.DECLARATION) {
                    text.checkIdentifier(destination.range)
                } else {
                    requireMetadata(text.isBoundary(destination.range.begin) && text.isBoundary(destination.range.end))
                }
                consume(destination, text)
            }
        }

        fun targetsForBinding(binding: ReflectionPack.Binding): List<CppTarget> = buildList(binding.destinations.size) {
            forEachCheckedDestination(binding) { destination, text ->
                val location = location(text, destination.range)
                val label = if (destination.relationship == ReflectionRelationship.DERIVED_VALUE) {
                    val end = minOf(location.endOffset, location.offset + 80)
                    val snippet = text.text.subSequence(location.offset, end).toString()
                    if (end < location.endOffset || '\n' in snippet) "" else snippet.replace(mappingWhitespace, " ").trim()
                } else {
                    text.text.subSequence(location.offset, location.endOffset).toString()
                }
                add(CppTarget(label, location, destination.relationship))
            }
        }

        fun <T> checkedResult(revisions: List<Revision>, matches: List<T>): Result.Mapped<T> {
            if (!observeRevisions(revisions)) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            val fileStamps = runReadActionBlocking { documentFiles.associateWith { it.modificationStamp } }
            val documentStamps = texts.values.map { it.file to it.stamp }.distinct()
            val result = Result.Mapped(matches, filesAreCurrent = { revisions.all(Revision::isCurrent) }) { additionalFiles ->
                runReadActionBlocking {
                    val manager = FileDocumentManager.getInstance()
                    fun clean(file: VirtualFile) =
                        file.isValid && manager.getCachedDocument(file)?.let(manager::isDocumentUnsaved) != true

                    fileStamps.all { (file, stamp) ->
                        clean(file) && file.modificationStamp == stamp
                    } && documentStamps.all { (file, stamp) ->
                        manager.getCachedDocument(file)?.let { it.modificationStamp == stamp } != false
                    } && additionalFiles.all { file ->
                        file in fileStamps || clean(file)
                    }
                }
            }
            if (!result.documentsAreCurrent()) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            return result
        }

        fun text(snapshot: ReflectionPack.Snapshot): CheckedText {
            val length = snapshot.editorLength ?: throw InvalidReflectionMetadata()
            val (root, path) = resolve(snapshot.file)
            val revision = check(root, path, snapshot.hash, MAX_TEXT_BYTES)
            texts[path]?.let { previous ->
                requireMetadata(previous.text.length == length && previous.hash.contentEquals(snapshot.editorHash))
                return previous
            }
            val file = vfs.findFileByNioFile(path) ?: vfs.refreshAndFindFileByNioFile(path)
                ?: throw Unavailable(Result.Unavailable.STALE)
            documentFiles.add(file)
            fun locate(): CheckedText? {
                val captured = runReadActionBlocking {
                    val manager = FileDocumentManager.getInstance()
                    val document = manager.getDocument(file) ?: return@runReadActionBlocking null
                    if (manager.isDocumentUnsaved(document)) {
                        throw Unavailable(Result.Unavailable.STALE)
                    }
                    if (document.textLength != length) {
                        return@runReadActionBlocking null
                    }
                    CheckedText(revision, file, document, document.modificationStamp, document.immutableCharSequence, snapshot.editorHash)
                } ?: return null
                val digest = editorHash(captured, indicator) ?: return null
                return captured.takeIf { digest.contentEquals(snapshot.editorHash) }
            }
            val text = locate() ?: run {
                file.refresh(false, false)
                locate() ?: throw Unavailable(Result.Unavailable.STALE)
            }
            texts[path] = text
            return text
        }

        private fun check(root: Root, path: Path, hash: ByteArray, maxSize: Long = MAX_VALIDATION_BYTES): Revision {
            val prior = checked[path]
            if (prior != null) {
                requireMetadata(prior.revision.realPath.startsWith(root.real))
                requireMetadata(prior.hash.contentEquals(hash) && prior.revision.size <= maxSize)
                return prior.revision
            }
            val revision = root.revision(path, Result.Unavailable.STALE)
            if (!checkDocuments(revision)) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            requireMetadata(revision.size <= maxSize && revision.size <= bytesRemaining)
            bytesRemaining -= revision.size
            val cached = diskHashes[revision]
            val digest = cached ?: hashFile(revision)
            if (!digest.contentEquals(hash) || !revision.isCurrent()) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            // Only reuse raw hashes where we also have a filesystem change time to catch restored mtimes.
            if (cached == null && revision.disk.canReuseBytes) {
                // Include the revision, map entry, digest, and both path strings in the budget.
                val estimatedBytes = 512L + 2L * (revision.path.toString().length + revision.realPath.toString().length)
                diskHashes.put(revision, digest, estimatedBytes)
            }
            checked[path] = CheckedFile(revision, digest)
            return revision
        }

        private fun hashFile(revision: Revision): ByteArray {
            val digest = fileDigest
            digest.reset()
            val buffer = hashBuffer
            try {
                Files.newInputStream(revision.realPath).use { stream ->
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
                        offset += length
                    }
                    if (offset != revision.size) {
                        throw Unavailable(Result.Unavailable.STALE)
                    }
                }
            } catch (_: IOException) {
                throw Unavailable(Result.Unavailable.STALE)
            }
            return digest.digest()
        }

        fun location(text: CheckedText, range: ReflectionPack.EditorRange): ReflectionLocation {
            requireMetadata(text.isBoundary(range.begin) && text.isBoundary(range.end))
            return runReadActionBlocking {
                if (text.document.modificationStamp != text.stamp) {
                    throw Unavailable(Result.Unavailable.STALE)
                }
                ReflectionLocation(text.file, text.stamp, range.begin, text.document.getLineNumber(range.begin) + 1, range.end)
            }
        }
    }

    private class EditorHash(val stamp: Long, val hash: ByteArray)

    private fun editorHash(source: CheckedText, indicator: ProgressIndicator): ByteArray? {
        synchronized(editorHashes) {
            editorHashes[source.document]?.takeIf { it.stamp == source.stamp }?.let { return it.hash }
        }
        val hash = try {
            utf8Sha256(source.text, checkCanceled = indicator::checkCanceled)
        } catch (_: CharacterCodingException) {
            return null
        }
        indicator.checkCanceled()
        synchronized(editorHashes) { editorHashes[source.document] = EditorHash(source.stamp, hash) }
        return hash
    }

    private class CheckedFile(val revision: Revision, val hash: ByteArray)

    private class CheckedText(
        val revision: Revision,
        val file: VirtualFile,
        val document: Document,
        val stamp: Long,
        val text: CharSequence,
        val hash: ByteArray,
    ) {
        fun isBoundary(offset: Int): Boolean = offset in 0..text.length &&
            (offset == 0 || offset == text.length || !text[offset].isLowSurrogate() || !text[offset - 1].isHighSurrogate())

        fun checkIdentifier(range: ReflectionPack.EditorRange) {
            val (start, end) = range
            requireMetadata(isBoundary(start) && isBoundary(end) && start < end &&
                text[start].isReflectionIdentifierStart() && (start == 0 || !text[start - 1].isReflectionIdentifierPart()) &&
                (end == text.length || !text[end].isReflectionIdentifierPart()) &&
                (start until end).all { text[it].isReflectionIdentifierPart() })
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
        val disk: DiskRevision,
    ) {
        val size: Long get() = disk.size
        val cacheable: Boolean get() = disk.key != null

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
                val disk = DiskRevision.read(real, followLinks = true) ?: throw NoSuchFileException(real.toString())
                requireMetadata(disk.regularFile)
                return Revision(path, real, disk)
            }
        }
    }

    private data class ValidatedMapping(
        val key: MappingKey,
        val revisions: List<Revision>,
        val sourceDocument: WeakReference<Document>?,
        val sourceStamp: Long?,
        val result: Result.Mapped<CppTarget>,
    )

    private sealed interface PackKey<T : Any> {
        val pack: Revision

        data class Index(override val pack: Revision) : PackKey<ReflectionPack.Index>
        data class Shader(override val pack: Revision, val id: String) : PackKey<IndexedShader>
        data class Reverse(override val pack: Revision, val file: ReflectionPack.FileKey) : PackKey<ReflectionPack.ReverseRecord>
    }

    private data class IndexedShader(val shader: ReflectionPack.Shader, val inputs: ReflectionPack.Inputs) {
        fun estimatedBytes(indicator: ProgressIndicator): Long {
            val snapshots = hashSetOf<ReflectionPack.Snapshot>()
            if (shader.snapshot !in inputs.snapshots) snapshots.add(shader.snapshot)
            var bytes = 128L + 64L * shader.bindings.size
            for (binding in shader.bindings) {
                indicator.checkCanceled()
                bytes += 64L * binding.destinations.size
                for (destination in binding.destinations) {
                    if (destination.snapshot !in inputs.snapshots) snapshots.add(destination.snapshot)
                }
            }
            return bytes + snapshots.sumOf(ReflectionPack.Snapshot::estimatedBytes)
        }
    }

    private data class MappingKey(
        val pack: Revision,
        val project: Path,
        val build: Path,
        val path: Path,
        val offset: Int,
    )

    private class Unavailable(val reason: Result.Unavailable) : Exception()

    private companion object {
        const val PARSED_PACK_BYTES = 16L * 1024 * 1024
        const val PACK_GENERATION_BYTES = 128L * 1024
        const val MAX_PACK_GENERATIONS = 128
        const val DISK_DIGEST_BYTES = 4L * 1024 * 1024
        const val VALIDATED_MAPPING_BYTES = 256L * 1024
        const val MAX_TEXT_BYTES = 64L * 1024 * 1024
        const val MAX_VALIDATION_BYTES = 512L * 1024 * 1024
    }
}

private val mappingWhitespace = Regex("\\s+")

private fun Char.isReflectionIdentifierStart(): Boolean = this >= '\u0080' || this in 'a'..'z' ||
    this in 'A'..'Z' || this == '_'

private fun Char.isReflectionIdentifierPart(): Boolean = isReflectionIdentifierStart() || this in '0'..'9'
