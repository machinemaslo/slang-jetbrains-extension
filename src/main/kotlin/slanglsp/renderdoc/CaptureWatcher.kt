package slanglsp.renderdoc

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectTrust
import slanglsp.discovery.ExecutableFinder
import slanglsp.editor.actions.renderdoc.CaptureImportTasks

/** Automatic replay permissions must never come from files checked into a project. */
@Service(Service.Level.APP)
@State(name = "RenderDocLocations", storages = [Storage("renderdocLocations.xml", roamingType = RoamingType.DISABLED)])
internal class CaptureLocations : SerializablePersistentStateComponent<CaptureLocations.State>(State()) {
    data class State(var directories: Map<String, List<String>> = emptyMap())

    fun set(project: Project, path: Path, trusted: Boolean) {
        updateState {
            val key = project.locationHash
            val old = it.directories[key].orEmpty()
            val next = if (trusted) (old + path.toString()).distinct() else old - path.toString()
            it.copy(directories = it.directories + (key to next))
        }
        project.service<CaptureRegistry>().changes.update { it + 1 }
        if (trusted) project.service<CaptureWatcher>().start()
    }

    fun trusted(project: Project): Set<Path> = state.directories[project.locationHash].orEmpty()
        .mapNotNull(ExecutableFinder::absolutePath).toSet()
}

private fun configuredLocations(): Set<Path> {
    val result = EnvironmentUtil.getValue("SLANG_RENDERDOC_CAPTURE_DIRS").orEmpty().split(File.pathSeparatorChar)
        .mapNotNullTo(mutableSetOf(), ExecutableFinder::absolutePath)
    val data = EnvironmentUtil.getValue(if (SystemInfo.isWindows) "APPDATA" else "XDG_DATA_HOME")
    val config = (data?.let(ExecutableFinder::absolutePath) ?: Path.of(System.getProperty("user.home"), ".local/share"))
        .resolve("qrenderdoc/UI.config")
    try {
        if (Files.isRegularFile(config) && Files.size(config) <= 1024 * 1024) {
            val json = Files.newBufferedReader(config).use { JsonParser.parseReader(it) }
            if (json.isJsonObject) {
                for (key in listOf("DefaultCaptureSaveDirectory", "TemporaryCaptureDirectory", "LastCaptureFilePath")) {
                    val value = json.asJsonObject.get(key) ?: continue
                    if (value.isJsonPrimitive) ExecutableFinder.absolutePath(value.asString)?.let(result::add)
                }
            }
        }
    } catch (_: IOException) {
        // Optional RenderDoc configuration can be rewritten while the IDE starts.
    } catch (_: JsonParseException) {
        // Other configured locations are still usable.
    }
    return result
}

@Service(Service.Level.PROJECT)
internal class CaptureWatcher(private val project: Project, private val scope: CoroutineScope) {
    private val started = AtomicBoolean()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            val registry = project.service<CaptureRegistry>()
            val defaults = withContext(Dispatchers.IO) { configuredLocations().toMutableSet() }
            project.basePath?.let { base ->
                for (name in listOf("captures", "renderdoc", "build/renderdoc", "build/captures")) {
                    defaults.add(Path.of(base, name))
                }
            }
            registry.changes.map {
                val state = registry.state
                val trusted = if (state.automatic) service<CaptureLocations>().trusted(project) else emptySet()
                val previous = registry.state.captures.keys.mapNotNull { ExecutableFinder.absolutePath(it)?.parent }
                val roots = buildSet {
                    if (state.discover) addAll(defaults)
                    addAll(previous)
                    addAll(trusted)
                }
                Triple(roots, trusted, state.discover)
            }.distinctUntilChanged().collectLatest { (roots, trusted, discover) ->
                watchCaptures(roots, registry.state.captures.keys) { path, revision ->
                    val key = path.toString()
                    if (!ProjectTrust.isTrusted(project) || key in registry.state.excluded) return@watchCaptures
                    val known = key in registry.state.captures
                    if (!known && !discover && path.parent !in trusted) return@watchCaptures
                    if (revision == null) {
                        if (known) registry.mark(key, CaptureStatus.MISSING)
                        else if (registry.status.remove(key) != null) registry.statusChanges.update { it + 1 }
                    } else if (known && service<CaptureAnalysis>().cachedDigest(revision) ==
                        registry.state.captures[key]
                    ) {
                        registry.mark(key, CaptureStatus.READY)
                    } else if ((!known || registry.state.revisions[key]?.let { it != revision.token() } == true) &&
                        path.parent in trusted && path.parent in service<CaptureLocations>().trusted(project) &&
                        revision.path == key && registry.state.automatic && key !in registry.state.disabled
                    ) {
                        try {
                            registry.importCapture(path, project.shaderConfiguration(), discovered = revision)
                        } catch (failure: RenderDocException) {
                            if (failure.reason !in setOf(Failure.OPEN, Failure.CHANGED)) {
                                project.service<CaptureImportTasks>().reportFailure(revision, failure)
                            }
                            throw failure
                        }
                    } else {
                        registry.mark(key, if (known) CaptureStatus.STALE else CaptureStatus.DISCOVERED)
                    }
                }
            }
        }
    }
}

/** Register before scanning. Watch the nearest existing parent when a build directory is absent. */
internal suspend fun watchCaptures(
    roots: Set<Path>,
    known: Set<String>,
    reloaded: (suspend () -> Unit)? = null,
    outputs: Set<Path> = emptySet(),
    built: suspend (Set<Path>) -> Unit = {},
    observe: ((Path) -> suspend (CaptureRevision?) -> Unit)? = null,
    changed: suspend (Path, CaptureRevision?) -> Unit = { _, _ -> },
) = withContext(Dispatchers.IO) {
    val pending = ConcurrentHashMap<Path, Job>()
    val candidates = hashMapOf<Path, suspend (CaptureRevision?) -> Unit>()
    val binaries = hashSetOf<Path>()
    var batch: Job? = null
    fun schedule(path: Path) {
        val name = path.fileName.toString()
        val signal = reloaded?.takeIf { name == "shader-reloaded" }
        if (signal != null) {
            pending.remove(path)?.cancel()
            pending[path] = launch {
                delay(250.milliseconds)
                if (Files.isRegularFile(path, NOFOLLOW_LINKS)) signal()
            }
            return
        }
        if (!name.endsWith(".rdc", true) || name.startsWith('.') || name.startsWith('~')) return
        val handler: suspend (CaptureRevision?) -> Unit = observe?.invoke(path) ?: { revision -> changed(path, revision) }
        val deliver = synchronized(candidates) {
            pending.remove(path)?.cancel()
            candidates.getOrPut(path) { handler }
        }
        val job = launch(start = CoroutineStart.LAZY) {
            repeat(3) { attempt ->
                try {
                    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                        deliver(null)
                        return@launch
                    }
                    val before = captureRevision(path)
                    delay((attempt + 1).seconds)
                    if (before.size > 0 && before == captureRevision(path)) {
                        deliver(before)
                        return@launch
                    }
                } catch (error: IOException) {
                    if (error is RenderDocException && error.reason !in setOf(Failure.OPEN, Failure.CHANGED)) {
                        return@launch
                    }
                }
            }
        }
        pending[path] = job
        job.invokeOnCompletion {
            synchronized(candidates) {
                if (pending.remove(path, job)) candidates.remove(path)
            }
        }
        job.start()
    }

    FileSystems.getDefault().newWatchService().use { watcher ->
        val watched = mutableMapOf<WatchKey, Path>()
        fun scan() {
            for (root in roots + outputs) {
                try {
                    val directory = generateSequence(root) { it.parent }
                        .firstOrNull { Files.isDirectory(it) } ?: continue
                    val key = directory.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                    watched[key] = directory
                    if (root == directory && root in roots) Files.newDirectoryStream(root).use { files -> files.forEach(::schedule) }
                } catch (_: IOException) {
                    // A missing or inaccessible directory must not stop other watches.
                }
            }
            known.mapNotNull(ExecutableFinder::absolutePath).filterNot { Files.exists(it) }.forEach(::schedule)
        }
        scan()
        while (true) {
            val key = runInterruptible { watcher.take() }
            val directory = watched[key]
            var rescan = false
            for (event in key.pollEvents()) {
                if (event.kind() == OVERFLOW || directory == null) {
                    rescan = true
                    continue
                }
                val path = directory.resolve(event.context() as Path)
                if (directory in roots) schedule(path)
                if (directory in outputs && path.fileName.toString().substringAfterLast('.').lowercase() in shaderExtensions) {
                    batch?.cancel()
                    synchronized(binaries) { binaries.add(path) }
                    batch = launch {
                        delay(500.milliseconds)
                        val files = synchronized(binaries) { binaries.toSet().also { binaries.clear() } }
                        if (files.isNotEmpty()) built(files)
                    }
                }
                if (roots.any { it.startsWith(path) } || outputs.any { it.startsWith(path) }) rescan = true
            }
            if (!key.reset()) {
                watched.remove(key)
                rescan = true
            }
            if (rescan) scan()
        }
    }
}
