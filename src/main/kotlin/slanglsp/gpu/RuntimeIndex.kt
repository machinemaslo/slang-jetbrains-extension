package slanglsp.gpu

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureStatus
import slanglsp.settings.project.ProjectSettings

internal class RuntimeSnapshot(
    val fragments: Map<String, RuntimeFragment> = emptyMap(),
    val registryRevision: Long = 0,
) {
    val dependencies = reverse { it.dependencies }
    val directories = buildSet {
        for (path in dependencies.keys) {
            for (index in path.lastIndex downTo 1) {
                if (path[index] == '/' && !add(path.substring(0, index))) break
            }
        }
    }
    val shaders = reverse { it.versions.matches.keys }
    val files = fragments.values.flatMap { it.files.entries }.groupBy({ it.key }, { it.value })
        .mapValues { (_, rows) -> merge(rows) }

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
    private val edits = MutableStateFlow(0L)
    private val publications = MutableStateFlow(emptySnapshot)
    val snapshots = combine(publications, registry.changes, edits) { _, _, _ -> snapshot }
    private val dirty = hashSetOf<String>()
    private var reset = false
    private val published get() = publications.value
    @Volatile private var hidden: Set<String> = emptySet()

    val snapshot: RuntimeSnapshot
        get() = published.takeIf { hidden.isEmpty() && it.registryRevision == registry.changes.value } ?: emptySnapshot

    fun file(path: String?): RuntimeFile? {
        val current = published
        if (path == null || current.registryRevision != registry.changes.value || path in hidden) return null
        return current.files[path]
    }

    // Keep an old protection while a dependency is being rechecked. This never introduces a fix.
    fun protectedOffsets(path: String?): Set<Int> = published.files[path]?.used.orEmpty()

    init {
        service<LocalSourceChanges>().onBufferInvalidation(this) { file -> changed(file) }
        service<LocalSourceChanges>().onChange(this) { file -> changed(file) }
        project.service<ProjectSettings>().onChange(this) { invalidate() }
        project.messageBus.connect(this).subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = invalidate()
        })
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = update(events)
                override fun after(events: List<VFileEvent>) = update(events)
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

    private fun update(events: List<VFileEvent>) {
        if (registry.state.captures.isEmpty()) return
        for (event in events) {
            val file = event.file
            if (event !is VFileContentChangeEvent) {
                val path = event.path
                val projectSource = path.endsWith(".slang") && project.basePath?.let { path.startsWith("$it/") } == true
                if (projectSource || path in published.directories) {
                    invalidate()
                    return
                }
            }
            if (file != null) changed(file)
        }
    }

    private fun changed(file: VirtualFile?) {
        if (registry.state.captures.isEmpty()) return
        if (file == null || file.name in configFiles) {
            invalidate()
            return
        }
        val snapshot = published
        val paths = snapshot.dependencies[file.path]
        if (paths != null) invalidate(paths)
        else if (file.extension == "slang" && snapshot.fragments.isEmpty()) invalidate()
    }

    @Synchronized
    private fun invalidate(paths: Set<String>? = null) {
        if (paths == null) {
            reset = true
            hidden = published.files.keys
        } else if (!reset && dirty.addAll(paths)) {
            hidden = hidden + published.affected(paths)
        }
        edits.value++
    }

    private suspend fun refresh(captures: Long, sources: Long) {
        val old = published
        val state = registry.state
        val active = state.captures.filterValues { it.isNotBlank() }.keys.filterTo(linkedSetOf()) {
            it !in state.disabled && (state.statuses[it] == null || state.statuses[it] == CaptureStatus.READY.name)
        }
        val rebuild = synchronized(this) { if (reset) null else dirty.toSet() }
        val keep = if (rebuild == null) emptyMap() else old.fragments.filter { (path, fragment) ->
            path in active && path !in rebuild && state.captures[path] == fragment.digest &&
                (registry.refreshes[path] ?: 0L) == fragment.refresh
        }
        val missing = active - keep.keys
        val built = if (missing.isEmpty() || !ProjectTrust.isTrusted(project)) emptyMap() else {
            project.service<CaptureGraph>().build(missing)
        }
        val next = RuntimeSnapshot(keep + built, captures)
        synchronized(this) {
            if (captures != registry.changes.value || sources != edits.value) return
            dirty.clear()
            reset = false
            hidden = emptySet()
            publications.value = next
        }
        if (old.files.isEmpty() && next.files.isEmpty()) return
        withContext(Dispatchers.EDT) {
            if (project.isDisposed) return@withContext
            for (file in FileEditorManager.getInstance(project).openFiles) {
                if (file.path !in old.files && file.path !in next.files) continue
                val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@RuntimeIndex)
            }
        }
    }

    override fun dispose() = Unit
}
