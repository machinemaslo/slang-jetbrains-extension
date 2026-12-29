package slanglsp.gpu.connections.index

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.changedFile
import slanglsp.gpu.connections.ResourceGraph
import slanglsp.gpu.model.ResourceFact
import slanglsp.settings.project.ProjectSettings

internal class StaticSnapshot(
    val graph: ResourceGraph = ResourceGraph(emptyMap()),
    val files: PersistentMap<String, VirtualFile> = persistentHashMapOf(),
    val hidden: Set<String> = emptySet(),
)

/** Owned by ResourceLinks. The listener only invalidates; the worker reads the latest overlay after a quiet period. */
internal class StaticIndex(
    private val project: Project,
    parent: Disposable,
    scope: CoroutineScope,
) {
    private val revision = MutableStateFlow(0L)
    private val updates: Job
    private val dirty = mutableMapOf<String, VirtualFile>()
    // Keep the previous marker paths across resets so removed links also get cleared.
    private var lastLinked: Set<String> = emptySet()
    private var reset = true
    @Volatile
    var scans = 0
        private set
    @Volatile
    var extractions = 0
        private set
    @Volatile
    var snapshot = StaticSnapshot()
        private set

    init {
        service<LocalSourceChanges>().onBufferInvalidation(parent, ::changed)
        service<LocalSourceChanges>().onChange(parent, ::changed)
        project.service<ProjectSettings>().onChange(parent) { changed(null) }
        val connection = project.messageBus.connect(parent)
        connection.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = changed(null)
        })
        // A rebuilt file index can replace or drop rows without a document or VFS event.
        connection.subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
            override fun exitDumbMode() = changed(null)
        })
        ApplicationManager.getApplication().messageBus.connect(parent).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = update(events, true)
                override fun after(events: List<VFileEvent>) = update(events, false)
            },
        )
        updates = scope.launch(Dispatchers.Default) {
            revision.collectLatest { stamp ->
                if (stamp != 0L) delay(170.milliseconds)
                if (project.isOpen && !project.isDisposed) {
                    refresh(stamp)
                }
            }
        }
    }

    private fun update(events: List<VFileEvent>, before: Boolean) {
        for (event in events) {
            val file = event.changedFile(before) ?: continue
            if (file.isDirectory) {
                if (file.isValid && ProjectFileIndex.getInstance(project).isInContent(file)) changed(null)
            } else {
                changed(file)
            }
        }
    }

    @Synchronized
    private fun changed(file: VirtualFile?) {
        val old = snapshot
        if (file == null) {
            reset = true
            snapshot = StaticSnapshot()
        } else {
            if (!candidate(file.name)) return
            val path = file.path
            val root = if (file.isValid) ProjectFileIndex.getInstance(project).getContentRootForFile(file) else null
            if (root == null && path !in old.files && path !in dirty) return
            dirty[path] = file
            val incident = old.graph.incident(path, root?.path.orEmpty())
            snapshot = StaticSnapshot(old.graph, old.files, old.hidden + incident)
        }
        revision.value++
    }

    private suspend fun refresh(stamp: Long) {
        val (old, pending) = synchronized(this) { snapshot to if (reset) null else dirty.toMap() }
        val overlay = hashMapOf<String, CharSequence>()
        val roots = hashMapOf<String, String>()
        val facts = hashMapOf<String, List<ResourceFact>>()
        val files = smartReadAction(project) {
            // Write-allowing read actions may restart.
            val updated = old.files.builder()
            overlay.clear()
            roots.clear()
            facts.clear()
            val index = FileBasedIndex.getInstance()
            val content = ProjectFileIndex.getInstance(project)
            val documents = FileDocumentManager.getInstance()
            fun add(file: VirtualFile, rows: List<ResourceFact>?) {
                ProgressManager.checkCanceled()
                if (!file.isValid || !candidate(file.name)) return
                val root = content.getContentRootForFile(file) ?: return
                val path = file.path
                updated[path] = file
                roots[path] = root.path
                val document = documents.getCachedDocument(file)
                if (document != null && documents.isDocumentUnsaved(document)) {
                    overlay[path] = document.immutableCharSequence
                } else {
                    facts[path] = rows ?: index.getFileData(resourceIndex, file, project)[RESOURCE_KEY].orEmpty()
                }
            }
            if (pending == null) {
                index.processValues(resourceIndex, RESOURCE_KEY, null, { file, rows ->
                    add(file, rows)
                    true
                }, GlobalSearchScope.projectScope(project))
                for (document in documents.unsavedDocuments) {
                    documents.getFile(document)?.let { add(it, null) }
                }
            } else {
                for ((path, file) in pending) {
                    updated.remove(path)
                    facts[path] = emptyList()
                    if (file.isValid && path == file.path) add(file, null)
                }
            }
            updated
        }
        for ((path, text) in overlay) {
            currentCoroutineContext().ensureActive()
            facts[path] = extract(path, text)
            extractions++
        }
        for ((path, rows) in facts) {
            if (rows.isEmpty()) files.remove(path)
        }
        val graph = ResourceGraph(facts, roots, old.graph)
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (revision.value != stamp || project.isDisposed) return
            if (pending == null) scans++
            reset = false
            dirty.clear()
            snapshot = StaticSnapshot(graph, files.build())
        }
        withContext(Dispatchers.EDT) {
            if (project.isDisposed || revision.value != stamp) return@withContext
            val linked = graph.linkedPaths
            for (file in FileEditorManager.getInstance(project).openFiles) {
                val path = file.path
                val hasLinks = path in linked
                val hadLinks = path in lastLinked
                if (!hasLinks && !hadLinks) continue
                if (pending != null && hasLinks == hadLinks && path !in graph.affected && path !in old.hidden) continue
                val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@StaticIndex)
            }
            lastLinked = linked
        }
    }

    @Synchronized
    fun clear() {
        updates.cancel()
        dirty.clear()
        snapshot = StaticSnapshot()
    }
}
