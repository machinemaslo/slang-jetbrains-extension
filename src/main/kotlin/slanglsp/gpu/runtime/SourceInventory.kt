package slanglsp.gpu.runtime

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import java.io.IOException
import java.util.HexFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.captureText
import slanglsp.analysis.sha256
import slanglsp.analysis.sourceDigest
import slanglsp.language.SlangFileType
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.shaderExtensions

private val defaultExtensions = shaderExtensions + setOf("slang", BUILD_EXTENSION, "slangh")

internal fun VirtualFile.isShaderBinary() = extension?.lowercase() in shaderExtensions

private val revisionIndex = ID.create<String, Void>("slang.gpu.revisions")

/** Index each saved revision once, independently of the number of projects and imported frames. */
internal class ShaderRevisionIndex : ScalarIndexExtension<String>() {
    override fun getName() = revisionIndex
    override fun getVersion() = 2
    override fun dependsOnFileContent() = true
    override fun getKeyDescriptor(): EnumeratorStringDescriptor = EnumeratorStringDescriptor.INSTANCE
    override fun getInputFilter() = FileBasedIndex.InputFilter {
        it.isShaderBinary() || it.fileType === SlangFileType || it.extension == "slangh"
    }

    override fun getIndexer() = DataIndexer<String, Void?, FileContent> { input ->
        val digest = if (input.file.isShaderBinary()) HexFormat.of().formatHex(sha256(input.content))
            else sourceDigest(captureText(input.contentAsText.toString()))
        mapOf(digest to null)
    }
}

internal class SourceKeys(frame: FrameAnalysis) {
    val extensions = hashSetOf<String>()
    val keys = buildSet {
        for (shader in frame.shaders.values) {
            if (shader.binary.isNotBlank()) add("hash:${shader.binary}")
            for ((path, digest) in shader.sources) {
                add("hash:$digest")
                add("name:${path.replace('\\', '/').substringAfterLast('/')}")
                val ext = path.substringAfterLast('.', "")
                if (ext.length in 1..16 && ext.all(Char::isLetterOrDigit)) extensions.add(ext)
            }
        }
    }
}

/** Names and digests select candidates. Only ShaderWorkspace can establish identity. */
internal class SourceInventory(private val project: Project) {
    private class Input(
        val file: VirtualFile,
        val path: String,
        val root: String,
        val stamp: Pair<Long, Long?>,
        val digest: String,
        val build: ShaderBuild? = null,
        var sourceRevision: ShaderSource.Revision? = null,
    ) {
        fun keys() = buildSet {
            add("hash:$digest")
            add("name:${path.substringAfterLast('/')}")
        }
    }

    internal class Selection(
        val sources: Map<String, RuntimeSource>,
        val artifacts: Map<String, String>,
        val candidates: Map<String, Map<String, Long>>,
        val revision: Long,
        val builds: Map<String, ShaderBuild>,
    )

    private val lock = Mutex()
    private val cache = WeightedCache<String, RuntimeSource>(64L * 1024 * 1024, 4096)

    fun releaseCachedSources() = cache.clear()

    private val inputs = hashMapOf<String, Input>()
    private val membership = hashMapOf<String, MutableSet<String>>()
    private val generations = hashMapOf<String, Long>()
    private val indexedKeys = hashSetOf<String>()
    private val dependencies = hashSetOf<String>()
    private var generation = 0L
    private val dirty = hashMapOf<String, VirtualFile>()
    @Volatile
    private var cold = true
    @Volatile
    private var extensions = defaultExtensions
    @Volatile
    var revision = 0L
        private set
    var discoveries = 0
        private set
    @Volatile
    var extractions = 0
        private set

    @Synchronized
    fun changed(file: VirtualFile): Boolean {
        if (file.extension !in extensions && !file.isShaderBinary() && file.fileType !== SlangFileType) return false
        dirty[file.path] = file
        revision++
        return true
    }

    @Synchronized
    fun reset() {
        cold = true
        dirty.clear()
        revision++
        if (lock.tryLock()) {
            try {
                clear()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun clear() {
        inputs.clear()
        membership.clear()
        generations.clear()
        indexedKeys.clear()
        dependencies.clear()
        cache.clear()
    }

    private fun remove(path: String) {
        val old = inputs.remove(path) ?: return
        generations.remove(path)
        cache.remove(path)
        for (key in old.keys()) {
            val paths = membership.getValue(key)
            paths.remove(path)
            if (paths.isEmpty()) membership.remove(key)
        }
    }

    private fun remember(input: Input, source: RuntimeSource) {
        input.sourceRevision = source.source.identity
        cache.put(input.path, source, 512L + source.source.text.length * 24L)
    }

    private fun stamp(file: VirtualFile): Pair<Long, Long?> {
        val documents = FileDocumentManager.getInstance()
        val overlay = documents.getCachedDocument(file)?.takeIf(documents::isDocumentUnsaved)
        return file.modificationStamp to overlay?.modificationStamp
    }

    private suspend fun text(file: VirtualFile): String {
        val overlay = readAction {
            val documents = FileDocumentManager.getInstance()
            documents.getCachedDocument(file)?.takeIf(documents::isDocumentUnsaved)?.immutableCharSequence
        }
        return captureText(overlay?.toString() ?: file.contentsToByteArray().toString(file.charset))
    }

    private suspend fun load(path: String, file: VirtualFile): Input? {
        val (root, stamp) = readAction {
            if (!file.isValid || file.path != path) return@readAction null
            val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file) ?: return@readAction null
            root.path to stamp(file)
        } ?: return null
        if (file.length > MAX_FILE_BYTES) return null
        extractions++
        if (file.extension == BUILD_EXTENSION) {
            if (file.length > MAX_BUILD_BYTES) return null
            val build = shaderBuild(text(file)) ?: return null
            return Input(file, path, root, stamp, build.binary, build)
        }
        if (file.isShaderBinary()) {
            val contents = file.contentsToByteArray()
            return Input(file, path, root, stamp, HexFormat.of().formatHex(sha256(contents)))
        }
        val text = text(file)
        if (text.length > MAX_FILE_BYTES) return null
        val source = ShaderSource(path, text, root)
        val input = Input(file, path, root, stamp, source.digest)
        remember(input, RuntimeSource(file, source))
        return input
    }

    private suspend fun update(keys: Set<String>): Long? {
        val (stamp, pending, full) = synchronized(this) {
            Triple(revision, dirty.toMutableMap(), cold)
        }
        if (full) {
            discoveries++
            clear()
        }
        val missing = keys - indexedKeys
        for (batch in missing.chunked(64)) {
            val matches = smartReadAction(project) {
                val scope = GlobalSearchScope.projectScope(project)
                val index = FileBasedIndex.getInstance()
                buildSet {
                    for (key in batch) {
                        val value = key.substringAfter(':')
                        when {
                            key.startsWith("name:") -> addAll(FilenameIndex.getVirtualFilesByName(value, scope))
                            value.length == 64 -> {
                                addAll(index.getContainingFiles(revisionIndex, value, scope))
                                addAll(index.getContainingFiles(shaderBuildIndex, value, scope))
                            }
                        }
                    }
                }
            }
            for (file in matches) if (file.path !in inputs) pending[file.path] = file
        }
        val requested = ArrayDeque(pending.entries.map { it.key to it.value })
        val seen = hashSetOf<String>()
        while (requested.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (path, file) = requested.removeFirst()
            if (!seen.add(path)) continue
            val tracked = path in inputs
            remove(path)
            val input = load(path, file) ?: continue
            if (!tracked && path !in dependencies && input.keys().none { it in keys || it in indexedKeys }) {
                cache.remove(path)
                continue
            }
            val build = input.build
            if (build != null) {
                // Manifest paths are comparison keys only. Never open arbitrary files from the manifest.
                val needed = build.inputs.keys.filterTo(hashSetOf()) { it !in inputs }
                dependencies.addAll(needed)
                extensions = extensions + needed.map { it.substringAfterLast('.', "") }
                if (needed.isNotEmpty()) {
                    val files = smartReadAction(project) {
                        val scope = GlobalSearchScope.projectScope(project)
                        needed.map { it.substringAfterLast('/') }.distinct().flatMap { name ->
                            FilenameIndex.getVirtualFilesByName(name, scope).filter { it.path in needed }
                        }
                    }
                    for (dependency in files) {
                        if (dependency.path !in inputs) seen.remove(dependency.path)
                        requested.add(dependency.path to dependency)
                    }
                }
            }
            inputs[path] = input
            generations[path] = ++generation
            for (key in input.keys()) membership.getOrPut(key) { hashSetOf() }.add(path)
        }
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (stamp != revision) return null
            dirty.clear()
            indexedKeys.addAll(missing)
            cold = false
        }
        return stamp
    }

    /** Look up new competitors after reading the edited files. */
    suspend fun competitors(paths: Set<String>, snapshot: RuntimeSnapshot): Set<String>? = lock.withLock {
        if (cold) return null
        try {
            update(emptySet()) ?: return null
            buildSet {
                for (path in paths) {
                    val input = inputs[path] ?: continue
                    for (key in input.keys()) {
                        addAll(snapshot.owners[key].orEmpty())
                    }
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    suspend fun select(captures: Map<String, CaptureMetadata>) =
        selectKeys(captures.mapValues { SourceKeys(it.value.analysis) })

    suspend fun selectKeys(captures: Map<String, SourceKeys>): Selection? = lock.withLock {
        for (capture in captures.values) {
            if (!extensions.containsAll(capture.extensions)) extensions = extensions + capture.extensions
        }
        try {
            val keys = captures.values.singleOrNull()?.keys ?: captures.values.flatMapTo(hashSetOf()) { it.keys }
            val stamp = update(keys) ?: return null
            val candidates = captures.mapValues { (_, capture) ->
                val paths = buildSet {
                    for (key in capture.keys) {
                        for (path in membership[key].orEmpty()) {
                            add(path)
                            val build = inputs[path]?.build ?: continue
                            for (dependency in build.inputs.keys) if (dependency in inputs) add(dependency)
                        }
                    }
                }
                paths.associateWith(generations::getValue)
            }
            val paths = candidates.values.singleOrNull()?.keys ?: candidates.values.flatMapTo(hashSetOf()) { it.keys }
            val sources = hashMapOf<String, RuntimeSource>()
            val artifacts = hashMapOf<String, String>()
            val builds = hashMapOf<String, ShaderBuild>()
            for (path in paths) {
                currentCoroutineContext().ensureActive()
                val input = inputs.getValue(path)
                if (input.build != null) {
                    builds[path] = input.build
                } else if (input.file.isShaderBinary()) {
                    artifacts[path] = input.digest
                } else {
                    sources[path] = cache[path] ?: run {
                        val source = input.sourceRevision?.restore() ?: ShaderSource(path, text(input.file), input.root)
                        if (source.digest != input.digest) return null
                        RuntimeSource(input.file, source).also { remember(input, it) }
                    }
                }
            }
            val current = readAction {
                paths.all { path ->
                    val input = inputs.getValue(path)
                    input.file.isValid && input.file.path == path && input.stamp == stamp(input.file)
                }
            }
            if (current && revision == stamp) Selection(sources, artifacts, candidates, stamp, builds) else null
        } catch (_: IOException) {
            null
        } finally {
            synchronized(this) {
                if (cold) clear()
            }
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
    }
}
