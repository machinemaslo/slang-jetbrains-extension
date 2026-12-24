package slanglsp.gpu.runtime

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.trustedProjects.TrustedProjectsListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import com.intellij.util.messages.MessageBusConnection
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.TestOnly
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.changedFile
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureStatus
import slanglsp.settings.project.ProjectSettings

internal class RuntimeSnapshot(
    val fragments: Map<String, RuntimeFragment> = emptyMap(),
    val registryRevision: Long = 0,
) {
    // Transient views created during an edit only need the retained captures. Build the full
    // reverse indexes on the worker when a snapshot is ready for publication.
    val dependencies by lazy { reverse { it.dependencies } }
    val candidates by lazy {
        reverse { fragment -> fragment.versions.matches.values.flatMapTo(hashSetOf()) { it.competitors } }
    }
    val owners by lazy { reverse { it.frame.candidateKeys(it.versions) } }
    val shaders by lazy { reverse { it.versions.matches.keys } }
    val files by lazy {
        fragments.values.singleOrNull()?.files ?: fragments.values.flatMap { it.files.entries }
            .groupBy({ it.key }, { it.value }).mapValues { (_, rows) -> merge(rows) }
    }

    fun prepare() {
        dependencies
        candidates
        owners
        files
    }

    fun affected(paths: Set<String>): Set<String> =
        paths.flatMapTo(hashSetOf()) { fragments[it]?.files?.keys.orEmpty() }

    private fun reverse(keys: (RuntimeFragment) -> Set<String>): Map<String, Set<String>> {
        val result = hashMapOf<String, MutableSet<String>>()
        for ((path, fragment) in fragments) {
            for (key in keys(fragment)) result.getOrPut(key) { linkedSetOf() }.add(path)
        }
        return result
    }

    private fun merge(rows: List<RuntimeFile>): RuntimeFile {
        if (rows.size == 1) return rows.single()
        fun <T> union(select: (RuntimeFile) -> Map<Int, Set<T>>): Map<Int, Set<T>> {
            val result = hashMapOf<Int, MutableSet<T>>()
            for (row in rows) {
                for ((offset, values) in select(row)) result.getOrPut(offset) { linkedSetOf() }.addAll(values)
            }
            return result
        }
        return RuntimeFile(
            rows.first().file, union { it.links }, rows.flatMapTo(hashSetOf()) { it.used },
            union { it.buffers }, union { it.findings },
        )
    }
}

private val emptySnapshot = RuntimeSnapshot()
private val configFiles = setOf("slangconfig.json", "compile_commands.json", "CMakeLists.txt", "CMakePresets.json")

/** Snapshot readers never wait for the background join, parse capture data or start a replay. */
@Service(Service.Level.PROJECT)
internal class RuntimeIndex(private val project: Project, scope: CoroutineScope) : Disposable {
    private val registry = project.service<CaptureRegistry>()
    private val graph = project.service<CaptureGraph>()
    @Volatile
    private var authorized = ProjectTrust.isTrusted(project)
    private val edits = MutableStateFlow(0L)
    private class Publication(val snapshot: RuntimeSnapshot, val visible: RuntimeSnapshot = snapshot)
    private val publications = MutableStateFlow(Publication(emptySnapshot))
    val snapshots = combine(publications, registry.changes, edits) { _, _, _ -> snapshot }
    private val dirty = hashSetOf<String>()
    private val pending = hashSetOf<String>()
    private var reset = false
    private val published get() = publications.value.snapshot

    @get:TestOnly
    val settled: Boolean
        @Synchronized get() = pending.isEmpty() && !reset

    val snapshot: RuntimeSnapshot
        get() {
            val publication = publications.value
            if (!authorized || publication.snapshot.registryRevision != registry.changes.value) return emptySnapshot
            return publication.visible
        }

    fun file(path: String?): RuntimeFile? = path?.let { snapshot.files[it] }

    // Keep an old protection while a dependency is being rechecked. This never introduces a fix.
    fun protectedOffsets(path: String?): Set<Int> = if (authorized) published.files[path]?.used.orEmpty() else emptySet()

    init {
        service<LocalSourceChanges>().onBufferInvalidation(this) { file -> changed(file) }
        service<LocalSourceChanges>().onChange(this) { file -> changed(file) }
        project.service<ProjectSettings>().onChange(this) { invalidate() }
        project.messageBus.connect(this).subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = invalidate()
        })
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        watchTrust(connection)
        connection.subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = update(events, true)
                override fun after(events: List<VFileEvent>) = update(events, false)
            },
        )
        scope.launch {
            combine(registry.changes, edits) { captures, sources -> captures to sources }
                .collectLatest { (captures, sources) ->
                    delay(90.milliseconds)
                    refresh(captures, sources)
                }
        }
    }

    @Suppress("UnstableApiUsage") // The supported SDK exposes trust revocation only through this topic.
    private fun watchTrust(connection: MessageBusConnection) {
        connection.subscribe(TrustedProjectsListener.TOPIC, object : TrustedProjectsListener {
            override fun onProjectTrusted(project: Project) {
                if (project == this@RuntimeIndex.project) invalidate()
            }

            override fun onProjectUntrusted(project: Project) {
                if (project == this@RuntimeIndex.project) {
                    authorized = false
                    invalidate()
                }
            }
        })
    }

    private fun update(events: List<VFileEvent>, before: Boolean) {
        if (registry.state.captures.isEmpty()) return
        for (event in events) {
            val file = event.changedFile(before) ?: continue
            if (file.isDirectory && file.isValid && ProjectFileIndex.getInstance(project).isInContent(file)) {
                invalidate()
                return
            }
            if (!file.isDirectory) changed(file, (event as? VFileCopyEvent)?.file?.path)
        }
    }

    private fun changed(file: VirtualFile?, copiedFrom: String? = null) {
        if (registry.state.captures.isEmpty()) return
        if (file == null) return invalidate()
        if (!file.isValid || !ProjectFileIndex.getInstance(project).isInContent(file)) return
        if (file.name in configFiles) return invalidate()
        synchronized(this) {
            if (!graph.inventory.changed(file)) return
            val path = file.path
            pending.add(path)
            val old = published
            invalidate(buildSet {
                addAll(old.dependencies[path].orEmpty())
                addAll(old.candidates[path].orEmpty())
                addAll(old.owners["name:${file.name}"].orEmpty())
                if (copiedFrom != null) {
                    addAll(old.dependencies[copiedFrom].orEmpty())
                    addAll(old.candidates[copiedFrom].orEmpty())
                }
            })
        }
    }

    @Synchronized
    private fun invalidate(paths: Set<String>? = null) {
        if (paths == null) {
            graph.inventory.reset()
            reset = true
            publications.value = Publication(published, emptySnapshot)
        } else {
            hide(paths)
        }
        edits.value++
    }

    private fun hide(paths: Set<String>) {
        if (reset || !dirty.addAll(paths)) return
        val old = published
        val retained = old.fragments - dirty
        publications.value = Publication(old, if (retained.isEmpty()) emptySnapshot else RuntimeSnapshot(retained, old.registryRevision))
    }

    private suspend fun refresh(captures: Long, sources: Long) {
        val old = published
        val state = registry.state
        val active = state.captures.filterValues { it.isNotBlank() }.keys.filterTo(linkedSetOf()) {
            it !in state.disabled && (state.statuses[it] == null || state.statuses[it] == CaptureStatus.READY.name)
        }
        val (invalid, paths) = synchronized(this) { (if (reset) null else dirty.toSet()) to pending.toSet() }
        val trusted = ProjectTrust.isTrusted(project)
        val rebuild = if (trusted && invalid != null && paths.isNotEmpty() && old.fragments.isNotEmpty()) {
            val competitors = withContext(Dispatchers.IO) { graph.inventory.competitors(paths, old) }
            synchronized(this) {
                if (sources != edits.value || captures != registry.changes.value) return
                hide(competitors ?: old.fragments.keys)
            }
            competitors?.plus(invalid)
        } else {
            invalid
        }
        val keep = if (rebuild == null || !trusted) emptyMap() else old.fragments.filter { (path, fragment) ->
            path in active && path !in rebuild && state.captures[path] == fragment.digest &&
                (registry.refreshes[path] ?: 0L) == fragment.refresh
        }
        val missing = active - keep.keys
        val built = if (missing.isEmpty() || !trusted) emptyMap() else {
            val reusable = if (rebuild != null && old.registryRevision == captures) old.fragments else emptyMap()
            graph.build(missing, reusable)
        }
        val unchanged = captures == old.registryRevision && keep.size == old.fragments.size && built.isEmpty()
        val next = if (unchanged) old else RuntimeSnapshot(keep + built, captures).apply { prepare() }
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (project.isDisposed || captures != registry.changes.value || sources != edits.value ||
                trusted != ProjectTrust.isTrusted(project)
            ) return
            if (active.isEmpty()) graph.inventory.reset()
            dirty.clear()
            pending.clear()
            reset = false
            authorized = trusted
            publications.value = Publication(next)
        }
        if (unchanged || old.files.isEmpty() && next.files.isEmpty()) return
        val changed = (old.fragments.keys + next.fragments.keys).filterTo(hashSetOf()) {
            old.fragments[it] !== next.fragments[it]
        }
        if (rebuild != null) changed.addAll(rebuild)
        val affected = old.affected(changed) + next.affected(changed)
        withContext(Dispatchers.EDT) {
            if (project.isDisposed) return@withContext
            for (file in FileEditorManager.getInstance(project).openFiles) {
                if (file.path !in affected) continue
                val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@RuntimeIndex)
            }
        }
    }

    override fun dispose() {
        authorized = false
        publications.value = Publication(emptySnapshot)
        graph.inventory.reset()
    }
}
