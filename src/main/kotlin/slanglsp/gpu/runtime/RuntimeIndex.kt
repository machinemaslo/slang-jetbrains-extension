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
import com.intellij.openapi.util.LowMemoryWatcher
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import com.intellij.util.messages.MessageBusConnection
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.collections.immutable.toPersistentHashMap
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
    val roots: SourceRoots = SourceRoots(),
    private val preparedFiles: Map<String, RuntimeFile>? = null,
) {
    // Transient views created during an edit only need the retained captures. Build the full
    // reverse indexes on the worker when a snapshot is ready for publication.
    val dependencies by lazy { reverse { it.dependencies } }
    val candidates by lazy {
        reverse { fragment -> fragment.versions.matches.values.flatMapTo(hashSetOf()) { it.competitors } }
    }
    val owners by lazy { reverse { it.versions.history.sourceKeys.keys } }
    // A renamed debug source can become ambiguous when an identical copy appears.
    val sourceCompetitors by lazy {
        fragments.filterValues { fragment ->
            fragment.versions.matches.any { (id, match) ->
                if (!match.current || match.source == null) return@any false
                val sources = fragment.frame.shaders.getValue(id).sources
                if (sources.isEmpty()) return@any false
                val recorded = sources.mapTo(hashSetOf()) { it.digest to it.path.replace('\\', '/').substringAfterLast('/') }
                match.revisions.any { (path, digest) -> (digest to path.substringAfterLast('/')) !in recorded }
            }
        }.keys
    }
    val binaryCompetitors by lazy {
        fragments.filterValues { fragment -> fragment.versions.matches.values.any { it.binary != null } }.keys
    }
    val files by lazy {
        preparedFiles ?: fragments.values.singleOrNull()?.files ?: fragments.values.flatMap { it.files.entries }
            .groupBy({ it.key }, { it.value }).mapValues { (_, rows) -> merge(rows) }
    }

    fun prepare() {
        dependencies
        candidates
        owners
        sourceCompetitors
        binaryCompetitors
        files
    }

    /** Compare contributors before merging so unchanged rows retain their identity across captures. */
    fun changedFiles(next: Map<String, RuntimeFragment>): Set<String> = buildSet {
        for (capture in fragments.keys + next.keys) {
            val before = fragments[capture]
            val after = next[capture]
            if (before === after) continue
            val old = before?.files.orEmpty()
            val current = after?.files.orEmpty()
            for ((path, row) in old) if (current[path] !== row) add(path)
            for (path in current.keys) if (path !in old) add(path)
        }
    }

    fun updated(
        next: Map<String, RuntimeFragment>, revision: Long, roots: SourceRoots, changed: Set<String>,
    ): RuntimeSnapshot {
        if (next.size <= 1) return RuntimeSnapshot(next, revision, roots)
        val rows = files.toPersistentHashMap().builder()
        for (path in changed) {
            val contributors = next.values.mapNotNull { it.files[path] }
            if (contributors.isEmpty()) rows.remove(path) else rows[path] = merge(contributors, next)
        }
        return RuntimeSnapshot(next, revision, roots, rows.build())
    }

    /** Invalidation can run in a write action. Resolve visibility only for requested paths. */
    fun retaining(retained: Map<String, RuntimeFragment>, requested: MutableSet<String>? = null): RuntimeSnapshot {
        if (retained.isEmpty() && requested == null) return emptySnapshot
        val removed = (fragments - retained.keys).values
        val original = files
        val visible = object : AbstractMap<String, RuntimeFile>() {
            override fun get(key: String): RuntimeFile? {
                if (removed.none { key in it.files }) return original[key]
                requested?.add(key)
                return retained.values.asSequence().mapNotNull { it.files[key] }.singleOrNull()
            }

            override fun containsKey(key: String) = get(key) != null
            override val entries: Set<Map.Entry<String, RuntimeFile>> by lazy {
                val view = this
                buildMap {
                    for (key in original.keys) {
                        val row = view[key] ?: continue
                        put(key, row)
                    }
                }.entries
            }
        }
        return RuntimeSnapshot(retained, registryRevision, roots, visible)
    }

    private fun reverse(keys: (RuntimeFragment) -> Set<String>): Map<String, Set<String>> {
        val result = hashMapOf<String, MutableSet<String>>()
        for ((path, fragment) in fragments) {
            for (key in keys(fragment)) result.getOrPut(key) { linkedSetOf() }.add(path)
        }
        return result
    }

    private fun merge(rows: List<RuntimeFile>, captures: Map<String, RuntimeFragment> = fragments): RuntimeFile {
        if (rows.size == 1) return rows.single()
        fun <T> union(select: (RuntimeFile) -> Map<Int, Set<T>>): Map<Int, Set<T>> {
            val result = hashMapOf<Int, MutableSet<T>>()
            for (row in rows) {
                for ((offset, values) in select(row)) result.getOrPut(offset) { linkedSetOf() }.addAll(values)
            }
            return result
        }
        fun <T> observations(select: (RuntimeFile) -> Map<Int, ObservationRows<T>>): Map<Int, ObservationRows<T>> {
            val result = hashMapOf<Int, MutableList<ObservationGroup<T>>>()
            for (row in rows) {
                for ((offset, values) in select(row)) result.getOrPut(offset) { arrayListOf() }.addAll(values.groups)
            }
            return result.mapValues { ObservationRows(it.value) }
        }
        val links = hashMapOf<Int, MutableList<RecordedLinks.Segment>>()
        val routes = hashMapOf<Int, MutableList<RouteGroup>>()
        val sites = SiteBuckets()
        val invocations = SiteBuckets()
        for (row in rows) {
            for ((offset, values) in row.sites) sites.add(offset, values)
            for ((offset, values) in row.invocations) invocations.add(offset, values)
            for ((offset, values) in row.links) values.appendTo(links.getOrPut(offset) { arrayListOf() })
            for ((offset, values) in row.routes) routes.getOrPut(offset) { arrayListOf() }.addAll(values)
        }
        return RuntimeFile(
            rows.first().file, links.mapValues { RecordedLinks(it.value) }, rows.flatMapTo(hashSetOf()) { it.used },
            observations { it.buffers }, observations { it.findings },
            sites = sites.build(), invocations = invocations.build(), endpoints = union { it.endpoints },
            previews = rows.flatMapTo(hashSetOf()) { it.previews }, routes = routes,
            limitedOffsets = rows.flatMapTo(hashSetOf()) { it.limitedOffsets },
        ) { site ->
            val fragment = captures.getValue(site.path)
            val access = fragment.byEvent.getValue(site.event).accesses.getOrNull(site.ordinal)
            access?.let { fragment.byResource[it.resource]?.inspection(it) }
        }
    }
}

private val emptySnapshot = RuntimeSnapshot()

/** Snapshot readers never wait for the background join, parse capture data or start a replay. */
@Service(Service.Level.PROJECT)
internal class RuntimeIndex(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val registry = project.service<CaptureRegistry>()
    private val graph = project.service<CaptureGraph>()
    @Volatile
    private var authorized = ProjectTrust.isTrusted(project)
    private val edits = MutableStateFlow(0L)
    private class Publication(val snapshot: RuntimeSnapshot, val visible: RuntimeSnapshot = snapshot)
    private val publications = MutableStateFlow(Publication(emptySnapshot))
    val snapshots = combine(publications, registry.changes, edits) { _, _, _ -> snapshot }
    private val dirty = hashSetOf<String>()
    private val provisional = hashSetOf<String>()
    private val pending = hashSetOf<String>()
    private var requested = ConcurrentHashMap.newKeySet<String>()
    private var selection: Pair<String, Set<String>>? = null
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

    @Synchronized
    fun selectionChanged(capture: String?, paths: Set<String>) {
        selection = capture?.let { it to paths }
    }

    // Keep an old protection while a dependency is being rechecked. This never introduces a fix.
    fun protectedOffsets(path: String?): Set<Int> = if (authorized) published.files[path]?.used.orEmpty() else emptySet()

    init {
        service<LocalSourceChanges>().onBufferInvalidation(this) { file -> changed(file) }
        service<LocalSourceChanges>().onChange(this) { file -> changed(file) }
        LowMemoryWatcher.register({ graph.inventory.releaseCachedSources() }, this)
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
                    registry.invalidateRequests()
                    invalidate()
                }
            }
        })
    }

    private fun update(events: List<VFileEvent>, before: Boolean) {
        if (registry.state.captures.isEmpty()) return
        for (event in events) {
            val file = event.changedFile(before) ?: continue
            if (before && event is VFilePropertyChangeEvent && event.propertyName == VirtualFile.PROP_NAME &&
                file.path in published.dependencies
            ) graph.trackRename(file)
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
        if (file.name in slanglsp.renderdoc.buildInputs) return invalidate()
        synchronized(this) {
            if (!graph.inventory.changed(file)) return
            val path = file.path
            pending.add(path)
            val old = published
            // Hide possible competitors immediately, but only rebuild confirmed matches after hashing.
            val possible = when {
                file.extension == BUILD_EXTENSION -> old.fragments.keys
                file.isShaderBinary() -> old.binaryCompetitors
                else -> old.sourceCompetitors
            }
            val visibilityChanged = provisional.addAll(possible)
            invalidate(buildSet {
                addAll(old.dependencies[path].orEmpty())
                addAll(old.candidates[path].orEmpty())
                addAll(old.owners["name:${file.name}"].orEmpty())
                if (copiedFrom != null) {
                    addAll(old.dependencies[copiedFrom].orEmpty())
                    addAll(old.candidates[copiedFrom].orEmpty())
                }
            }, visibilityChanged)
        }
    }

    @Synchronized
    private fun invalidate(paths: Set<String>? = null, visibilityChanged: Boolean = false) {
        if (paths == null) {
            graph.inventory.reset()
            reset = true
            publications.value = Publication(published, emptySnapshot)
        } else {
            hide(paths, visibilityChanged)
        }
        edits.value++
    }

    private fun hide(paths: Set<String>, visibilityChanged: Boolean = false) {
        if (reset) return
        val changed = dirty.addAll(paths)
        if (!changed && !visibilityChanged) return
        val old = published
        val retained = old.fragments - dirty - provisional
        publications.value = Publication(old, old.retaining(retained, requested))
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
        val roots = SourceRoots(state.recordedRoot, state.localRoot)
        val keep = if (rebuild == null || !trusted || roots != old.roots) emptyMap() else old.fragments.filter { (path, fragment) ->
            path in active && path !in rebuild && state.captures[path] == fragment.digest &&
                (registry.refreshes[path] ?: 0L) == fragment.refresh
        }
        val missing = active - keep.keys
        val built = if (missing.isEmpty() || !trusted) emptyMap() else {
            val reuseMappings = rebuild != null && old.registryRevision == captures && roots == old.roots
            graph.build(missing, old.fragments, reuseMappings)
        }
        val unchanged = captures == old.registryRevision && keep.size == old.fragments.size && built.isEmpty()
        val fragments = if (unchanged) old.fragments else keep + built
        val changed = if (unchanged) emptySet() else old.changedFiles(fragments)
        val next = if (unchanged) old else old.updated(fragments, captures, roots, changed).apply { prepare() }
        val affected = changed.toMutableSet()
        // Registry and trust resets hide every row, including rows that can later be reused.
        if (rebuild == null || captures != old.registryRevision) {
            affected.addAll(old.files.keys)
            affected.addAll(next.files.keys)
        }
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (project.isDisposed || captures != registry.changes.value || sources != edits.value ||
                trusted != ProjectTrust.isTrusted(project)
            ) return
            if (active.isEmpty()) graph.inventory.reset()
            selection?.let { (path, files) ->
                if (old.fragments[path] !== next.fragments[path]) {
                    affected.addAll(files)
                    selection = null
                }
            }
            dirty.clear()
            provisional.clear()
            pending.clear()
            reset = false
            authorized = trusted
            publications.value = Publication(next)
            affected.addAll(requested)
            requested = ConcurrentHashMap.newKeySet()
        }
        if (affected.isEmpty()) return
        // Publication committed the affected paths. A newer edit may cancel refresh, but
        // the daemon still needs to see these changes even if the next snapshot reuses them.
        scope.launch(Dispatchers.EDT) {
            if (project.isDisposed) return@launch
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
