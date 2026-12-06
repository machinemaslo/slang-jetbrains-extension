package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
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
import slanglsp.language.SlangFileType
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings

/** Revisions of the live server's source and settings for editor request caches. */
@Service(Service.Level.PROJECT)
internal class LiveSourceRevisions(private val project: Project) : Disposable {
    private val changes = AtomicLong()

    init {
        val editors = FileEditorManager.getInstance(project)
        val files = ProjectFileIndex.getInstance(project)
        service<LocalSourceChanges>().onChange(this) { file ->
            // External sources opened in this project can also be synced to its language server.
            if (!project.isDisposed && (file == null || editors.isFileOpen(file) || files.isInContent(file))) {
                changes.incrementAndGet()
            }
        }
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) = sourceChanged(file)

                override fun fileClosed(source: FileEditorManager, file: VirtualFile) = sourceChanged(file)
            },
        )
        ProjectSettings.getInstance(project).onChange(this) { changes.incrementAndGet() }
    }

    override fun dispose() = Unit

    private fun sourceChanged(file: VirtualFile) {
        if (file.isInLocalFileSystem && file.fileType === SlangFileType) {
            changes.incrementAndGet()
        }
    }

    fun capture(file: VirtualFile, document: Document, client: LspClient): Revision =
        Revision(client, file.url, document, document.modificationStamp, sourceRevision())

    fun sourceRevision(): SourceRevision = SourceRevision(
        changes.get(),
        VirtualFileManager.getInstance().modificationCount,
        ProjectRootModificationTracker.getInstance(project).modificationCount,
        ServerSettings.analysisGeneration(project),
    )

    data class Revision(
        val client: LspClient,
        val url: String,
        val document: Document,
        val stamp: Long,
        val source: SourceRevision,
    )

    data class SourceRevision(val changes: Long, val vfs: Long, val roots: Long, val server: Long)
}
