package slanglsp.analysis

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import java.nio.file.Path
import slanglsp.compiler.WorkspaceSearchPaths
import slanglsp.compiler.isStandaloneSlangSource
import slanglsp.language.SlangFileType
import slanglsp.server.nativeclient.LiveSourceRevisions
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

/** Reuse the same include observation and server choice for highlighting and hover. */
@Service(Service.Level.PROJECT)
internal class EditorIncludeInputs(private val project: Project) : Disposable {
    enum class Scope { STANDALONE, PROJECT, WORKSPACE }

    data class Selection(val scope: Scope, val snapshotPaths: Set<Path>?, val revision: Long)

    private data class Input(
        val url: String,
        val document: Document,
        val stamp: Long,
        val disks: Long,
        val buffers: Long,
        val roots: Long,
        val editors: Long,
        val smart: Boolean,
        val settings: SourceAnalysisSettings,
    )

    private data class Includes(val scope: Scope, val candidates: IncludeCandidates)

    private class Entry(var input: Input?, val includes: Includes, var selection: Selection)

    private val files = ProjectFileIndex.getInstance(project)
    private val editors = FileEditorManager.getInstance(project)
    private val documents = FileDocumentManager.getInstance()
    private val vfs = LocalFileSystem.getInstance()
    private val settings = ProjectSettings.getInstance(project)
    private val revisions = project.service<LiveSourceRevisions>()
    private val localChanges = service<LocalSourceChanges>()
    private val entries = mutableMapOf<VirtualFile, Entry>()
    private var watchRequests = emptySet<LocalFileSystem.WatchRequest>()
    private var nextRevision = 0L
    @Volatile private var paths = emptySet<Path>()
    private var disposed = false

    val hasWatchedPaths: Boolean get() = paths.isNotEmpty()

    fun watches(path: Path): Boolean = paths.any { it.startsWith(path) }

    fun revision(file: VirtualFile): Long = synchronized(entries) { entries[file]?.selection?.revision ?: 0L }

    /** Called under read access, so the dependency graph and its watch are installed before a VFS write. */
    fun select(file: VirtualFile, document: Document, forHover: Boolean = false): Selection {
        val input = Input(
            file.url, document, document.modificationStamp, VirtualFileManager.getInstance().modificationCount,
            localChanges.modificationCount, ProjectRootModificationTracker.getInstance(project).modificationCount,
            revisions.editorRevision(), !DumbService.isDumb(project), settings.sourceAnalysisSettings(),
        )
        synchronized(entries) {
            entries[file]?.takeIf { it.input == input }?.let { return it.selection }
        }

        val includes = collect(file, document.immutableCharSequence, input)
        val candidates = includes.candidates
        synchronized(entries) {
            val previous = entries[file]
            if (previous?.input == input) return previous.selection

            val stillStale = previous?.selection?.snapshotPaths?.any(candidates.paths::contains) == true
            // Before the first watch, slangd may already have loaded this file for diagnostics.
            val unobserved = forHover && previous == null
            // Watch missing external candidates for shadowing without starting a verifier for them.
            val needsSnapshot = candidates.paths.isNotEmpty() &&
                (stillStale || candidates.hasExternalHeader || unobserved || hasUnsyncedInclude(candidates.paths))
            val snapshot = candidates.paths.takeIf { needsSnapshot }
            if (disposed || project.isDisposed || !editors.isFileOpen(file)) return Selection(includes.scope, snapshot, 0)

            // Windows Path equality ignores case, but the verifier sends the include spelling to slangd.
            val selection = previous?.selection?.takeIf {
                previous.includes == includes && it.snapshotPaths?.map(Path::toString) == snapshot?.map(Path::toString)
            } ?: Selection(includes.scope, snapshot, ++nextRevision)
            entries[file] = Entry(input, includes, selection)
            updateWatches(previous?.includes?.candidates, candidates)
            return selection
        }
    }

    fun markChanged(changed: List<Path>): Boolean = synchronized(entries) {
        var matches = false
        for (entry in entries.values) {
            val includes = entry.includes.candidates.paths
            if (changed.any { path -> includes.any { it.startsWith(path) } }) {
                entry.input = null
                entry.selection = entry.selection.copy(snapshotPaths = includes, revision = ++nextRevision)
                matches = true
            }
        }
        matches
    }

    fun forget(file: VirtualFile) {
        synchronized(entries) {
            val entry = entries.remove(file) ?: return
            updateWatches(entry.includes.candidates, null)
        }
    }

    private fun collect(file: VirtualFile, text: CharSequence, input: Input): Includes {
        if (input.settings.predefinedMacros.isEmpty()) {
            if (isStandaloneSlangSource(file, text)) return Includes(Scope.STANDALONE, IncludeCandidates(emptySet()))

            projectIncludes(file, text, files)?.let { return Includes(Scope.PROJECT, IncludeCandidates(it)) }
        }
        val directories by lazy(LazyThreadSafetyMode.NONE) { searchDirectories(file, input) }
        val candidates = literalIncludeCandidates(file, text, files) { directories }
        return Includes(Scope.WORKSPACE, candidates)
    }

    private fun searchDirectories(file: VirtualFile, input: Input): List<Path> = buildSet {
        addAll(project.configuredIncludePaths(input.settings.additionalIncludePaths.asSequence().filterNotNull()))
        file.toNioPath().parent?.let(::add)
        for (open in editors.openFiles) {
            if (open.isInLocalFileSystem && open.fileType === SlangFileType) open.toNioPath().parent?.let(::add)
        }
        if (input.settings.enableSearchingSubDirectoriesOfWorkspace) {
            project.basePath?.let { add(Path.of(it)) }
            if (input.smart) {
                project.service<WorkspaceSearchPaths>().get().mapTo(this, Path::of)
            }
        }
    }.toList()

    private fun hasUnsyncedInclude(paths: Set<Path>): Boolean =
        documents.unsavedDocuments.any { document ->
            val file = documents.getFile(document) ?: return@any false
            file.isInLocalFileSystem && file.fileType !== SlangFileType && file.toNioPath() in paths
        }

    // Guarded by entries. Project directories are already watched by the IDE.
    private fun updateWatches(previous: IncludeCandidates?, current: IncludeCandidates?) {
        if (previous?.paths.orEmpty() != current?.paths.orEmpty()) {
            paths = entries.values.flatMapTo(hashSetOf()) { it.includes.candidates.paths }
        }
        if (previous?.externalPaths.orEmpty() != current?.externalPaths.orEmpty()) {
            val directories = entries.values.flatMapTo(hashSetOf()) { entry ->
                entry.includes.candidates.externalPaths.mapNotNull { it.parent?.toString() }
            }
            watchRequests = vfs.replaceWatchedRoots(watchRequests, emptyList(), directories)
        }
    }

    override fun dispose() {
        synchronized(entries) {
            disposed = true
            vfs.removeWatchedRoots(watchRequests)
            watchRequests = emptySet()
            entries.clear()
            paths = emptySet()
        }
    }
}
