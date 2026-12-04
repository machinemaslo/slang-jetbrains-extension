package slanglsp.highlighting.branches

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiFile
import java.nio.file.Path
import java.util.WeakHashMap
import slanglsp.server.nativeclient.serverStatusChanged
import slanglsp.settings.project.ProjectSettings

/** Reuse the last editor pass; restart just its consumers when a candidate include changes. */
@Service(Service.Level.PROJECT)
internal class BranchHighlights(private val project: Project) : Disposable {
    class Entry(val stamp: Long, val path: Path, val settings: ProjectSettings.State) {
        var includes: Set<Path> = emptySet()
        var missingNames: Set<String> = emptySet()
        var ranges: List<TextRange>? = null
    }

    private val entries = WeakHashMap<PsiFile, Entry>()
    private var revision = 0L

    init {
        ProjectSettings.getInstance(project).onChange(this, ::clear)
        project.messageBus.connect(this).subscribe(serverStatusChanged, Runnable(::clear))
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.isInLocalFileSystem) changed(setOf(file.toNioPath()), false)
            }
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val paths = buildSet {
                        for (event in events) {
                            if (event.fileSystem.protocol != "file") continue
                            add(Path.of(event.path))
                            if (event is VFileMoveEvent) add(Path.of(event.oldPath))
                            if (event is VFilePropertyChangeEvent && event.isRename) add(Path.of(event.oldPath))
                        }
                    }
                    if (paths.isNotEmpty()) changed(paths, events.any { it.file?.isDirectory == true })
                }
            },
        )
    }

    @Synchronized
    fun entry(file: PsiFile, stamp: Long, path: Path, settings: ProjectSettings.State): Entry {
        val last = entries[file]
        if (last != null && last.stamp == stamp && last.settings == settings && last.path == path) return last
        return Entry(stamp, path, settings).also { entries[file] = it }
    }

    @Synchronized
    fun revision() = revision

    @Synchronized
    fun cached(entry: Entry) = entry.ranges

    @Synchronized
    fun watch(file: PsiFile, entry: Entry, includes: ProbeIncludes, before: Long): Boolean {
        if (entries[file] !== entry) return false
        entry.includes = includes.watched
        entry.missingNames = includes.missingNames
        // A header may have changed between the snapshot and registering the watch.
        if (entry.includes.isNotEmpty() && before != revision) {
            entries.remove(file)
            restart(listOf(file))
            return false
        }
        return true
    }

    @Synchronized
    fun publish(file: PsiFile, entry: Entry, ranges: List<TextRange>) {
        if (entries[file] === entry) entry.ranges = ranges
    }

    @Synchronized
    fun current(file: PsiFile, entry: Entry) = entries[file] === entry

    private fun clear() {
        val affected = synchronized(this) {
            revision++
            entries.keys.toList().also { entries.clear() }
        }
        restart(affected)
    }

    private fun changed(paths: Set<Path>, directories: Boolean) {
        val affected = synchronized(this) {
            revision++
            val files = entries.filterValues { entry ->
                paths.any { it in entry.includes || it.fileName?.toString() in entry.missingNames } ||
                    (directories && entry.includes.any { dependency -> paths.any(dependency::startsWith) })
            }.keys.toList()
            files.forEach(entries::remove)
            files
        }
        restart(affected)
    }

    private fun restart(files: List<PsiFile>) {
        if (files.isEmpty()) return
        ApplicationManager.getApplication().invokeLater({
            for (file in files) {
                if (file.isValid && FileEditorManager.getInstance(project).isFileOpen(file.virtualFile)) {
                    DaemonCodeAnalyzer.getInstance(project).restart(file, this)
                }
            }
        }, project.disposed)
    }

    override fun dispose() = Unit
}
