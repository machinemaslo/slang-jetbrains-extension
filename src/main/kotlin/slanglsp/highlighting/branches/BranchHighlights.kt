package slanglsp.highlighting.branches

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiFile
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import slanglsp.server.nativeclient.serverStatusChanged
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

/** Reuse the last editor pass; restart just its consumers when a candidate include changes. */
@Service(Service.Level.PROJECT)
internal class BranchHighlights(private val project: Project, private val scope: CoroutineScope) : Disposable {
    class Entry(
        file: PsiFile,
        collected: ReferenceQueue<PsiFile>,
        val stamp: Long,
        val path: Path,
        val settings: SourceAnalysisSettings,
    ) : WeakReference<PsiFile>(file, collected) {
        val editorFile: VirtualFile = file.virtualFile
        var watches: WatchGroup? = null
        val includes: Set<Path> get() = watches?.key?.paths.orEmpty()
        var ranges: List<TextRange>? = null
        var task: Job? = null
    }

    class WatchKey(val paths: Set<Path>, val missingNames: Set<String>) {
        private val hash = 31 * paths.hashCode() + missingNames.hashCode()

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean =
            this === other || other is WatchKey && hash == other.hash && paths == other.paths && missingNames == other.missingNames
    }

    class WatchGroup(val key: WatchKey) {
        val entries = mutableSetOf<Entry>()
    }

    private val entries = mutableMapOf<VirtualFile, Entry>()
    private val collected = ReferenceQueue<PsiFile>()
    private val groups = mutableMapOf<WatchKey, WatchGroup>()
    private val byPath = mutableMapOf<Path, MutableSet<WatchGroup>>()
    private val byMissingName = mutableMapOf<String, MutableSet<WatchGroup>>()
    private val compiler = Mutex()
    private var revision = 0L
    private val projectSettings = ProjectSettings.getInstance(project)
    val headers = ProbeHeaders()

    init {
        projectSettings.onChange(this) { clear(onlyIfSettingsChanged = true) }
        val connection = project.messageBus.connect(this)
        connection.subscribe(serverStatusChanged, Runnable { clear() })
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                if (!source.isFileOpen(file)) {
                    close(file)
                }
            }
        })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.isInLocalFileSystem) {
                    close(file)
                    changed(setOf(file.toNioPath()))
                }
            }
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val paths = mutableSetOf<Path>()
                val directories = mutableSetOf<Path>()
                for (event in events) {
                    if (event.fileSystem.protocol != "file") continue

                    val directory = if (event is VFileCreateEvent) event.isDirectory else event.file?.isDirectory == true
                    fun record(path: String) {
                        val file = Path.of(path)
                        paths.add(file)
                        if (directory) directories.add(file)
                    }

                    record(event.path)
                    if (event is VFileMoveEvent) record(event.oldPath)
                    if (event is VFilePropertyChangeEvent && event.isRename) record(event.oldPath)
                }
                if (paths.isNotEmpty()) changed(paths, directories)
            }
            },
        )
    }

    @Synchronized
    fun entry(file: PsiFile, stamp: Long, path: Path): Entry {
        removeCollected()
        val virtualFile = file.virtualFile
        val last = entries[virtualFile]
        val settings = projectSettings.sourceAnalysisSettings()
        if (last != null && last.get() === file && last.stamp == stamp && last.settings == settings && last.path == path) {
            return last
        }
        last?.let(::discard)
        return Entry(file, collected, stamp, path, settings).also { entries[virtualFile] = it }
    }

    @Synchronized
    fun revision() = revision

    @Synchronized
    fun cached(entry: Entry) = entry.ranges

    @Synchronized
    fun request(file: PsiFile, entry: Entry, compute: () -> List<TextRange>?) {
        if (!owns(file, entry) || entry.ranges != null || entry.task != null) return

        entry.task = scope.launch(Dispatchers.IO) {
            try {
                val ranges = compiler.withLock { coroutineToIndicator { compute() } } ?: return@launch
                // Publish and dirty the daemon pass in the same EDT turn. A warm worker
                // can otherwise finish before the pass that requested it has applied.
                withContext(Dispatchers.EDT) {
                    ensureActive()
                    synchronized(this@BranchHighlights) {
                        if (!owns(file, entry)) return@withContext
                        entry.ranges = ranges
                    }
                    if (ranges.isNotEmpty()) restartOpenFile(file)
                }
            } finally {
                synchronized(this@BranchHighlights) { entry.task = null }
            }
        }
    }

    @Synchronized
    fun watch(file: PsiFile, entry: Entry, includes: ProbeIncludes, before: Long): Boolean {
        if (!owns(file, entry)) return false
        unwatch(entry)
        if (includes.watched.isEmpty() && includes.missingNames.isEmpty()) return true

        // A header may have changed between the snapshot and registering the watch.
        if (before != revision) {
            entries.remove(entry.editorFile)
            restart(listOf(file))
            return false
        }

        val key = WatchKey(includes.watched, includes.missingNames)
        val group = groups[key] ?: run {
            // Detach the key from the probe's maps, which also own disk observations.
            val saved = WatchKey(includes.watched.toSet(), includes.missingNames.toSet())
            WatchGroup(saved).also { watches ->
                for (path in saved.paths) {
                    byPath.getOrPut(path, ::mutableSetOf).add(watches)
                }
                for (name in saved.missingNames) {
                    byMissingName.getOrPut(name, ::mutableSetOf).add(watches)
                }
                groups[saved] = watches
            }
        }
        group.entries.add(entry)
        entry.watches = group
        return true
    }

    private fun unwatch(entry: Entry) {
        val group = entry.watches ?: return
        entry.watches = null
        group.entries.remove(entry)
        if (group.entries.isNotEmpty()) return

        val key = group.key
        groups.remove(key)
        for (path in key.paths) {
            byPath[path]?.let { watches ->
                watches.remove(group)
                if (watches.isEmpty()) byPath.remove(path)
            }
        }
        for (name in key.missingNames) {
            byMissingName[name]?.let { watches ->
                watches.remove(group)
                if (watches.isEmpty()) byMissingName.remove(name)
            }
        }
    }

    private fun discard(entry: Entry) {
        entry.task?.cancel()
        unwatch(entry)
    }

    private fun removeCollected() {
        while (true) {
            val entry = collected.poll() as? Entry ?: return
            entries.remove(entry.editorFile, entry)
            discard(entry)
        }
    }

    @Synchronized
    private fun close(file: VirtualFile) {
        removeCollected()
        entries.remove(file)?.let(::discard)
    }

    @Synchronized
    fun current(file: PsiFile, entry: Entry) = owns(file, entry)

    private fun owns(file: PsiFile, entry: Entry): Boolean = entry.get() === file && entries[entry.editorFile] === entry

    private fun clear(onlyIfSettingsChanged: Boolean = false) {
        val affected = synchronized(this) {
            if (onlyIfSettingsChanged) {
                val settings = projectSettings.sourceAnalysisSettings()
                if (entries.values.all { it.settings == settings }) return
            }
            revision++
            val files = entries.values.mapNotNull(Entry::get)
            for (entry in entries.values) {
                entry.task?.cancel()
                entry.watches = null
            }
            entries.clear()
            groups.clear()
            byPath.clear()
            byMissingName.clear()
            files
        }
        restart(affected)
    }

    private fun changed(paths: Set<Path>, directories: Set<Path> = emptySet()) {
        val affected = synchronized(this) {
            removeCollected()
            headers.invalidate(paths, directories)
            revision++
            val affectedGroups = mutableSetOf<WatchGroup>()
            for (path in paths) {
                byPath[path]?.let(affectedGroups::addAll)
                path.fileName?.let { byMissingName[it.toString()] }?.let(affectedGroups::addAll)
            }
            if (directories.isNotEmpty()) {
                for ((dependency, watching) in byPath) {
                    if (dependency.isWithin(directories)) affectedGroups.addAll(watching)
                }
            }
            affectedGroups.flatMap(WatchGroup::entries).mapNotNull { entry ->
                discard(entry)
                if (entries.remove(entry.editorFile, entry)) entry.get() else null
            }
        }
        restart(affected)
    }

    private fun restart(files: List<PsiFile>) {
        if (files.isEmpty()) return
        scope.launch(Dispatchers.EDT) {
            if (project.isDisposed) return@launch

            files.forEach(::restartOpenFile)
        }
    }

    private fun restartOpenFile(file: PsiFile) {
        if (!project.isDisposed && file.isValid && FileEditorManager.getInstance(project).isFileOpen(file.virtualFile)) {
            DaemonCodeAnalyzer.getInstance(project).restart(file, this)
        }
    }

    @Synchronized
    override fun dispose() {
        for (entry in entries.values) entry.task?.cancel()
        entries.clear()
    }
}
