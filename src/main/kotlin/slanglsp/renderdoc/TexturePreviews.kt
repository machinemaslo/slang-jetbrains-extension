package slanglsp.renderdoc

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.LowMemoryWatcher
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.HexFormat
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.sha256

private const val DISK_LIMIT = 128L * 1024 * 1024

/** Project authorization is checked even for hits shared with another capture tab. */
@Service(Service.Level.PROJECT)
internal class TexturePreviews(private val project: Project) : Disposable {
    private val details = DetailCache()

    init {
        LowMemoryWatcher.register({ details.clear() }, this)
    }

    override fun dispose() = details.clear()

    suspend fun load(
        path: String,
        digest: String,
        items: List<ImageRequest>,
        settleDelay: Duration = Duration.ZERO,
    ): Map<ImageRequest, Preview> =
        authorized(path, digest) { runtime, revision, host, allowed ->
            val backend = "${host.version}:${host.host}:${host.localGpus}"
            val retain = service<GpuPreferences>().state.retain
            service<PreviewCache>().store.load(digest, backend, items, retain, settleDelay) { missing ->
                runtime.inspectResource(revision, host, RenderDocOperation.Images(missing), project, allowed)
            }
        }

    suspend fun inspect(path: String, digest: String, query: ReplayQuery): ReplayData =
        authorized(path, digest) { runtime, revision, host, allowed ->
            val data = details.load(revision, digest, host, query) {
                runtime.inspectResource(revision, host, RenderDocOperation.Detail(query), project, allowed)
            }
            val gpu = host.localGpus.singleOrNull()
            if (data.device.isBlank() || gpu == null) data else data.copy(device = "${data.device} · $gpu")
        }

    /** Experimental replay results must never enter the capture's thumbnail cache. */
    suspend fun <T> preview(path: String, digest: String, operation: RenderDocOperation<T>): T =
        authorized(path, digest) { runtime, revision, host, allowed ->
            runtime.inspectResource(revision, host, operation, project, allowed)
        }

    private suspend fun <T> authorized(
        path: String,
        digest: String,
        block: suspend (RenderDocRuntime, CaptureRevision, RenderDocInstallation, () -> Boolean) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            val registry = project.service<CaptureRegistry>()
            val revision = captureRevision(Path.of(path))
            fun authorized(): Boolean {
                if (project.isDisposed || !ProjectTrust.isTrusted(project)) return false
                val state = registry.state
                return revision.path == path && state.ready(path, digest) && state.revisions[path] == revision.token()
            }
            if (!authorized()) throw RenderDocException(Failure.CHANGED)
            val settings = service<GpuPreferences>().state
            val runtime = service<RenderDocRuntime>()
            val host = runtime.installation(settings.settings())
            val result = block(runtime, revision, host, ::authorized)
            revision.checkCurrent()
            if (!authorized()) throw RenderDocException(Failure.CHANGED)
            result
        }
}

/** Authorization wraps every lookup, including hits. Replacements and measurements never enter this cache. */
internal class DetailCache {
    private data class Key(
        val revision: CaptureRevision, val digest: String, val host: RenderDocInstallation, val query: ReplayQuery,
    )

    private val entries = WeightedCache<Key, ReplayData>(48L * 1024 * 1024, 256)
    private val misses = Mutex()

    fun clear() = entries.clear()

    suspend fun load(
        revision: CaptureRevision, digest: String, host: RenderDocInstallation, query: ReplayQuery,
        fetch: suspend () -> ReplayData,
    ): ReplayData {
        if (query.kind == QueryKind.MEASURE) return fetch()
        val key = Key(revision, digest, host, query)
        entries[key]?.let { return it }
        return misses.withLock {
            entries[key]?.let { return it }
            val data = fetch()
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            entries.put(key, data, data.weight())
            data
        }
    }

    private fun ReplayData.weight(): Long {
        fun Texels.size() = with(spec) { width.toLong() * height * channels * bytes }
        fun List<String>.sizeBytes() = sumOf { 64L + 2L * it.length }
        return 1024L + (page?.bytes?.size ?: 0) + (page?.priorBytes?.size ?: 0) +
            (tile?.size() ?: 0L) + (prior?.size() ?: 0L) + rows.sumOf { 128L + it.cells.sizeBytes() } +
            properties.sumOf { 192L + 2L * it.label.length + it.values.sizeBytes() }
    }
}

private data class PreviewKey(val digest: String, val backend: String, val request: ImageRequest) {
    fun filename(): String {
        val bytes = "$IMAGE_VERSION:$backend:$request".encodeToByteArray()
        return "$digest-${HexFormat.of().formatHex(sha256(bytes))}.rgb"
    }
}

/** Only completed, bounded previews are cached. Native replay is already serialized application-wide. */
@Service(Service.Level.APP)
internal class PreviewCache(private val scope: CoroutineScope) : Disposable {
    val store = PreviewStore(PathManager.getSystemDir().resolve("slang/renderdoc/thumbnails"))

    init {
        LowMemoryWatcher.register({ store.releaseMemory() }, this)
    }

    override fun dispose() = store.releaseMemory()

    fun forget(digest: String) {
        scope.launch(Dispatchers.IO) { store.clear(digest) }
    }
}

internal class PreviewStore(private val directory: Path) {
    private val memory = WeightedCache<PreviewKey, Preview>(64L * 1024 * 1024, 1024)
    private val misses = Mutex()

    fun releaseMemory() = memory.clear()

    fun diskBytes(): Long = directory.toFile().listFiles().orEmpty().sumOf { it.length() }

    suspend fun load(
        digest: String,
        backend: String,
        items: List<ImageRequest>,
        retain: Boolean,
        settleDelay: Duration = Duration.ZERO,
        render: suspend (List<ImageRequest>) -> List<Preview>,
    ): Map<ImageRequest, Preview> {
        require(digest.length == 64 && digest.all { it in "0123456789abcdef" })
        require(items.size <= IMAGE_BATCH && items.count { it.large } <= 1)
        val keys = items.distinct().map { PreviewKey(digest, backend, it) }
        val result = mutableMapOf<ImageRequest, Preview>()
        for (key in keys) memory[key]?.let { result[key.request] = it }
        if (result.size == keys.size) return result
        // Debounce native/disk misses, never completed memory hits or another tab holding the lock.
        delay(settleDelay)
        // A waiter rechecks each item after the preceding batch, including partially overlapping batches.
        misses.withLock {
            val pending = mutableListOf<PreviewKey>()
            fun publish(key: PreviewKey, preview: Preview) {
                result[key.request] = preview
                val image = preview.image ?: return
                memory.put(key, preview, image.width * image.height * 4L)
            }
            for (key in keys) {
                if (key.request in result) continue
                val cached = memory[key] ?: if (retain && !key.request.large) read(key) else null
                if (cached != null) publish(key, cached) else pending.add(key)
            }
            if (pending.isNotEmpty()) {
                val previews = render(pending.map { it.request })
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                for ((i, key) in pending.withIndex()) publish(key, previews[i])
                if (retain) persist(pending.filter { !it.request.large }, result)
            }
        }
        return result
    }

    private fun read(key: PreviewKey): Preview? {
        val file = directory.resolve(key.filename())
        if (!Files.exists(file)) return null
        return try {
            readPreview(file, false)
        } catch (_: IOException) {
            null
        }
    }

    private fun persist(keys: List<PreviewKey>, results: Map<ImageRequest, Preview>) {
        if (keys.isEmpty()) return
        try {
            Files.createDirectories(directory)
            for (key in keys) {
                val preview = results.getValue(key.request)
                if (preview.image == null) continue
                val temp = Files.createTempFile(directory, "preview", ".tmp")
                try {
                    preview.writeThumbnail(temp)
                    Files.move(temp, directory.resolve(key.filename()), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            var bytes = 0L
            val files = directory.toFile().listFiles().orEmpty().filter { it.extension == "rgb" }
            for (file in files.sortedByDescending { it.lastModified() }) {
                bytes += file.length()
                if (bytes > DISK_LIMIT) Files.deleteIfExists(file.toPath())
            }
        } catch (_: IOException) {
            // A full or read-only IDE cache must not prevent inspection.
        }
    }

    suspend fun clear(digest: String? = null) = withContext(Dispatchers.IO) {
        misses.withLock {
            memory.removeKeysMatching { digest == null || it.digest == digest }
            for (file in directory.toFile().listFiles().orEmpty()) {
                if (digest == null || file.name.startsWith("$digest-")) file.delete()
            }
        }
    }
}
