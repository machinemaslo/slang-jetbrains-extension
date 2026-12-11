package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.platform.lsp.api.LspClient
import java.util.concurrent.atomic.AtomicLong
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.compiler.isStandaloneSlangSource
import slanglsp.language.SlangFileType
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings

/** Revisions of the live server's source and settings for editor request caches. */
@Service(Service.Level.PROJECT)
internal class LiveSourceRevisions(private val project: Project) : Disposable {
    private val changes = AtomicLong()
    private val editorChanges = AtomicLong()
    private val files = ProjectFileIndex.getInstance(project)
    private val sources = project.service<ProjectSlangChanges>()
    private val settings = ProjectSettings.getInstance(project)

    init {
        val editors = FileEditorManager.getInstance(project)
        service<LocalSourceChanges>().onChange(this) { file ->
            // External sources opened in this project can also be synced to its language server.
            if (!project.isDisposed && (file == null || editors.isFileOpen(file) || files.isInContent(file))) {
                changes.incrementAndGet()
            }
        }
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) = editorChanged(file)

                override fun fileClosed(source: FileEditorManager, file: VirtualFile) = editorChanged(file)
            },
        )
        settings.onChange(this) { changes.incrementAndGet() }
    }

    override fun dispose() = Unit

    private fun editorChanged(file: VirtualFile) {
        if (!file.isInLocalFileSystem || file.fileType !== SlangFileType) return

        editorChanges.incrementAndGet()
        // Keep the text revision separate from the server's workspace rebuild on a tab change.
        if (!files.isInContent(file) || FileDocumentManager.getInstance().isFileModified(file)) {
            changes.incrementAndGet()
        }
    }

    // slangd can rebuild its internal workspace on a tab change even when our source inputs match.
    fun workspaceRevision(): WorkspaceRevision = WorkspaceRevision(sourceRevision(), editorRevision())

    fun editorRevision(): Long = editorChanges.get()

    fun capture(file: VirtualFile, document: Document, client: LspClient): Revision =
        Revision(client, file.url, document, document.modificationStamp, sourceRevision())

    fun documentSymbolsRevision(file: VirtualFile, document: Document): SourceRevision {
        val standalone = settings.sourceAnalysisSettings().predefinedMacros.isEmpty() &&
            files.isInContent(file) && isStandaloneSlangSource(file, document.immutableCharSequence)
        return sourceRevision(
            vfs = if (standalone) sources.projectDiskRevision else VirtualFileManager.getInstance().modificationCount,
            standalone = standalone,
        )
    }

    fun sourceRevision(): SourceRevision = sourceRevision(VirtualFileManager.getInstance().modificationCount)

    private fun sourceRevision(vfs: Long, standalone: Boolean = false): SourceRevision = SourceRevision(
        changes.get(),
        vfs,
        ProjectRootModificationTracker.getInstance(project).modificationCount,
        ServerSettings.analysisGeneration(project),
        standalone,
    )

    data class Revision(
        val client: LspClient,
        val url: String,
        val document: Document,
        val stamp: Long,
        val source: SourceRevision,
    )

    data class SourceRevision(val changes: Long, val vfs: Long, val roots: Long, val server: Long, val standalone: Boolean = false)

    data class WorkspaceRevision(val source: SourceRevision, val editors: Long)
}
