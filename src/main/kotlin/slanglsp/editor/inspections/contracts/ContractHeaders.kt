package slanglsp.editor.inspections.contracts

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import slanglsp.analysis.LocalSourceChanges

private val headerPath = Regex("""[a-zA-Z0-9_./-]{1,512}\.(?:h|hpp|hh|hxx)""")

/** Resolve just the named file, without following symlinks or crossing a content root. */
private fun headerPath(project: Project, shader: VirtualFile, relative: String): Pair<VirtualFile, String>? {
    if (!shader.isInLocalFileSystem || !headerPath.matches(relative)) return null
    val root = ProjectFileIndex.getInstance(project).getContentRootForFile(shader) ?: return null
    val directory = VfsUtilCore.getRelativePath(shader.parent ?: return null, root) ?: return null
    val parts = directory.split('/').filterTo(mutableListOf()) { it.isNotEmpty() }
    for (part in relative.split('/')) {
        when (part) {
            "" -> return null
            "." -> continue
            ".." -> if (parts.removeLastOrNull() == null) return null
            else -> parts.add(part)
        }
    }
    return root to parts.joinToString("/")
}

internal class HeaderSnapshot(val file: VirtualFile, val document: Document) {
    val stamp = document.modificationStamp
}

/** Per-inspection snapshots only. A new pass always sees the current document, including unsaved edits. */
internal class ContractHeaders(private val project: Project, private val shader: VirtualFile) {
    val dependencies = mutableSetOf<String>()
    private val snapshots = mutableMapOf<String, HeaderSnapshot?>()
    private val layouts = mutableMapOf<Pair<String, String>, HostLayout?>()

    fun assertions(relative: String, host: String): HostLayout? {
        val key = relative to host
        if (key in layouts) return layouts[key]
        if (layouts.size >= 4) return null
        val layout = snapshot(relative)?.let { hostAssertions(it.document.immutableCharSequence, host) }
        layouts[key] = layout
        return layout
    }

    fun snapshot(relative: String): HeaderSnapshot? {
        if (relative in snapshots) return snapshots[relative]
        val result = load(relative)
        snapshots[relative] = result
        return result
    }

    private fun load(relative: String): HeaderSnapshot? {
        val (root, path) = headerPath(project, shader, relative) ?: return null
        dependencies.add("${root.path}/$path")
        var file = root
        for (part in path.split('/')) {
            file = file.findChild(part) ?: return null
            if (file.`is`(VFileProperty.SYMLINK) || file.name != part) return null
        }
        if (file.isDirectory || file.length > MAX_HEADER_SIZE || file.path != file.canonicalPath ||
            ProjectFileIndex.getInstance(project).getContentRootForFile(file) != root
        ) return null
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
        if (document.textLength > MAX_HEADER_SIZE) return null
        return HeaderSnapshot(file, document)
    }
}

/** Watch exact paths, including missing headers, only for shaders inspected on the fly. */
@Service(Service.Level.PROJECT)
internal class ContractWatches(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val watched = ConcurrentHashMap<VirtualFile, Set<String>>()
    private val pending = mutableSetOf<VirtualFile>()
    private var refresh: Job? = null

    init {
        service<LocalSourceChanges>().onBufferInvalidation(this) { file -> changed(file?.path) }
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                watched.remove(file)
            }
        })
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = invalidate(events)
                override fun after(events: List<VFileEvent>) = invalidate(events)
            },
        )
    }

    fun track(shader: VirtualFile, paths: Set<String>) {
        if (paths.isEmpty()) watched.remove(shader) else watched[shader] = paths.toSet()
    }

    private fun invalidate(events: List<VFileEvent>) {
        if (watched.isEmpty()) return
        if (events.size > 128) return changed(null)
        for (event in events) {
            changed(event.path)
            event.file?.path?.takeIf { it != event.path }?.let(::changed)
        }
    }

    @Synchronized
    private fun changed(path: String?) {
        var affected = false
        for ((shader, paths) in watched) {
            if (path == null || paths.any { it == path || it.startsWith("$path/") }) {
                pending.add(shader)
                affected = true
            }
        }
        if (!affected) return
        refresh?.cancel()
        refresh = scope.launch(Dispatchers.EDT) {
            delay(200.milliseconds)
            if (project.isDisposed) return@launch
            val files = synchronized(this@ContractWatches) { pending.toList().also { pending.clear() } }
            for (shader in files) {
                if (!shader.isValid || !FileEditorManager.getInstance(project).isFileOpen(shader)) {
                    watched.remove(shader)
                    continue
                }
                val psi = PsiManager.getInstance(project).findFile(shader) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@ContractWatches)
            }
        }
    }

    override fun dispose() = Unit
}
