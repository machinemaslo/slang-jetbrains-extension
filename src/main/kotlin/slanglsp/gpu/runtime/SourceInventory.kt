package slanglsp.gpu.runtime

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.IOException
import java.util.HexFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.captureText
import slanglsp.analysis.sha256
import slanglsp.language.SlangFileType
import slanglsp.language.directiveAwareTokens
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameAnalysis

private val binaries = setOf("spv", "dxil", "dxbc", "cso")
private val defaultExtensions = binaries + "slang"

internal fun FrameAnalysis.candidateKeys(versions: ResourceVersions? = null): Set<String> = buildSet {
    for ((key, shader) in shaders) {
        // A matching entry alone cannot displace an exact source. A new copy with the same digest can.
        if (versions?.verifiedMatch(key)?.source == null) add("entry:${shader.entryName}")
        if (shader.binary.isNotBlank()) add("hash:${shader.binary}")
        for ((path, digest) in shader.sources) {
            add("hash:$digest")
            add("name:${path.replace('\\', '/').substringAfterLast('/')}")
        }
    }
}

/** Entry names and digests select candidates. Only ShaderWorkspace can establish identity. */
internal class SourceInventory(private val project: Project) {
    private class Input(
        val file: VirtualFile,
        val path: String,
        val root: String,
        val stamp: Pair<Long, Long?>,
        val bytes: Long,
        val digest: String,
        val entries: Set<String>?,
    ) {
        fun keys() = buildSet {
            add("hash:$digest")
            add("name:${path.substringAfterLast('/')}")
            entries?.forEach { add("entry:$it") }
        }
    }

    internal class Selection(
        val sources: Map<String, RuntimeSource>,
        val artifacts: Map<String, String>,
        val candidates: Map<String, Map<String, Long>>,
        val revision: Long,
    )

    private val lock = Mutex()
    private val cache = WeightedCache<String, RuntimeSource>(64L * 1024 * 1024, 4096)
    private val inputs = hashMapOf<String, Input>()
    private val membership = hashMapOf<String, MutableSet<String>>()
    private val generations = hashMapOf<String, Long>()
    private var generation = 0L
    private val dirty = hashMapOf<String, VirtualFile>()
    private var bytes = 0L
    @Volatile
    private var cold = true
    private var indexedExtensions = emptySet<String>()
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
        if (file.extension !in extensions && file.fileType !== SlangFileType) return false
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
        cache.clear()
        bytes = 0L
    }

    private fun remove(path: String) {
        val old = inputs.remove(path) ?: return
        generations.remove(path)
        bytes -= old.bytes
        cache.remove(path)
        for (key in old.keys()) {
            val paths = membership.getValue(key)
            paths.remove(path)
            if (paths.isEmpty()) membership.remove(key)
        }
    }

    private fun remember(input: Input, source: RuntimeSource) {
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
        if (file.length > MAX_FILE_BYTES) throw IOException()
        extractions++
        if (file.extension in binaries) {
            val contents = file.contentsToByteArray()
            return Input(file, path, root, stamp, contents.size.toLong(), HexFormat.of().formatHex(sha256(contents)), null)
        }
        val text = text(file)
        if (text.length > MAX_FILE_BYTES) throw IOException()
        val source = ShaderSource(path, text, root)
        val entries = mutableSetOf<String>()
        var previous = ""
        for (token in directiveAwareTokens(text)) {
            if (token.text == "(") entries.add(previous)
            previous = token.text
        }
        val input = Input(file, path, root, stamp, maxOf(file.length, text.length.toLong()), source.digest, entries)
        remember(input, RuntimeSource(file, source))
        return input
    }

    private suspend fun update(required: Set<String>): Long? {
        val (stamp, pending, discover) = synchronized(this) {
            val discover = if (cold) defaultExtensions + required else required - indexedExtensions
            extensions = if (cold) discover else indexedExtensions + required
            Triple(revision, dirty.toMutableMap(), discover)
        }
        val full = "slang" in discover
        if (discover.isNotEmpty()) {
            val files = smartReadAction(project) {
                val scope = GlobalSearchScope.projectScope(project)
                buildSet {
                    if (full) addAll(FileTypeIndex.getFiles(SlangFileType, scope))
                    for (extension in discover) addAll(FilenameIndex.getAllFilesByExt(project, extension, scope))
                }
            }
            if (full) {
                discoveries++
                clear()
            }
            for (file in files) pending[file.path] = file
        }
        for ((path, file) in pending) {
            currentCoroutineContext().ensureActive()
            remove(path)
            val input = load(path, file) ?: continue
            bytes += input.bytes
            inputs[path] = input
            generations[path] = ++generation
            for (key in input.keys()) membership.getOrPut(key) { hashSetOf() }.add(path)
            if (bytes > 128L * 1024 * 1024 || inputs.size > 65_536) return null
        }
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (stamp != revision) return null
            dirty.clear()
            indexedExtensions = extensions
            cold = false
        }
        return stamp
    }

    /** Look up new competitors after reading the edited files, including edits that changed the entry name. */
    suspend fun competitors(paths: Set<String>, snapshot: RuntimeSnapshot): Set<String>? = lock.withLock {
        if (cold) return null
        try {
            update(emptySet()) ?: return null
            buildSet {
                for (path in paths) {
                    val input = inputs[path] ?: continue
                    for (key in input.keys()) {
                        val owners = snapshot.owners[key] ?: continue
                        val source = if (key.startsWith("entry:")) cache[path]?.source else null
                        if (source == null) {
                            addAll(owners)
                            continue
                        }
                        for (capture in owners) {
                            val fragment = snapshot.fragments.getValue(capture)
                            val matches = fragment.frame.shaders.any { (id, shader) ->
                                shader.entryName == key.substringAfter(':') && fragment.versions.verifiedMatch(id)?.source == null &&
                                    source.declares(shader) && source.reflects(shader)
                            }
                            if (matches) add(capture)
                        }
                    }
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    suspend fun select(captures: Map<String, CaptureMetadata>): Selection? = lock.withLock {
        val shaders = captures.values.flatMap { it.analysis.shaders.values }
        val required = shaders.flatMap { shader -> shader.sources.map { it.path.substringAfterLast('.', "") } }
            .filter { it.length in 1..16 && it.all(Char::isLetterOrDigit) }.toSet()
        if (required.size > 32) return null
        if (!cold && (indexedExtensions.union(required) - defaultExtensions).size > 32) reset()
        try {
            val stamp = update(required) ?: return null
            val candidates = captures.mapValues { (_, capture) ->
                val paths = buildSet {
                    for (key in capture.analysis.candidateKeys()) addAll(membership[key].orEmpty())
                }
                paths.associateWith(generations::getValue)
            }
            val paths = candidates.values.flatMapTo(hashSetOf()) { it.keys }
            val sources = hashMapOf<String, RuntimeSource>()
            val artifacts = hashMapOf<String, String>()
            for (path in paths) {
                currentCoroutineContext().ensureActive()
                val input = inputs.getValue(path)
                if (input.entries == null) {
                    artifacts[path] = input.digest
                } else {
                    sources[path] = cache[path] ?: run {
                        val source = ShaderSource(path, text(input.file), input.root)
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
            if (current && revision == stamp) Selection(sources, artifacts, candidates, stamp) else null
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
