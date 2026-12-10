package slanglsp.analysis

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.psi.search.GlobalSearchScope
import java.util.concurrent.atomic.AtomicLong
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage

/** Revisions for analyses that read the project overlay or the broader declaration-index scope. */
@Service(Service.Level.PROJECT)
internal class ProjectSlangChanges(private val project: Project) : Disposable {
    private val changedPsi = AtomicLong()
    private val files = ProjectFileIndex.getInstance(project)
    private val roots = ProjectRootModificationTracker.getInstance(project)
    private val projectDocuments = AtomicLong()
    private val indexedDocuments = AtomicLong()
    private val projectDisk = AtomicLong()
    private val indexedDisk = AtomicLong()

    init {
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childAdded(event: PsiTreeChangeEvent) = psiChanged(event)

            override fun childRemoved(event: PsiTreeChangeEvent) = psiChanged(event)

            override fun childReplaced(event: PsiTreeChangeEvent) = psiChanged(event)

            override fun childMoved(event: PsiTreeChangeEvent) = psiChanged(event)

            override fun childrenChanged(event: PsiTreeChangeEvent) = psiChanged(event)

            override fun propertyChanged(event: PsiTreeChangeEvent) = psiChanged(event)
        }, this)
        service<LocalSourceChanges>().onChange(this) { file ->
            if (!project.isDisposed) {
                if (file == null || files.isInContent(file) || GlobalSearchScope.projectScope(project).contains(file)) {
                    projectDocuments.incrementAndGet()
                    indexedDocuments.incrementAndGet()
                } else if (GlobalSearchScope.allScope(project).contains(file)) {
                    indexedDocuments.incrementAndGet()
                }
            }
        }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = diskChanged(events, before = true)

                override fun after(events: List<VFileEvent>) = diskChanged(events, before = false)
            },
        )
    }

    private fun psiChanged(event: PsiTreeChangeEvent) {
        // The platform's language tracker also advances on file additions with an unknown PSI language.
        if (event.file?.language === SlangLanguage.INSTANCE) changedPsi.incrementAndGet()
    }

    private fun diskChanged(events: List<VFileEvent>, before: Boolean) {
        if (project.isDisposed) return

        val projectScope by lazy { GlobalSearchScope.projectScope(project) }
        val indexScope by lazy { GlobalSearchScope.allScope(project) }
        var indexChanged = false
        // Check both sides of moves and renames, including changes to and from a Slang file type.
        for (event in events) {
            val file = when (event) {
                is VFileCreateEvent -> if (before) null else event.file
                is VFileCopyEvent -> if (before) null else event.newParent.findChild(event.newChildName)
                is VFileDeleteEvent -> if (before) event.file else null
                is VFileMoveEvent, is VFilePropertyChangeEvent -> event.file
                else -> if (before) null else event.file
            } ?: continue
            if (file.isDirectory || file.fileType === SlangFileType ||
                event is VFilePropertyChangeEvent && event.isRename
            ) {
                if (files.isInContent(file) || projectScope.contains(file)) {
                    projectDisk.incrementAndGet()
                    indexedDisk.incrementAndGet()
                    return
                }
                indexChanged = indexChanged || indexScope.contains(file)
            }
        }
        if (indexChanged) indexedDisk.incrementAndGet()
    }

    val projectDocumentRevision: Long get() = projectDocuments.get()
    val projectDiskRevision: Long get() = projectDisk.get()
    val slangPsiRevision: Long get() = changedPsi.get()

    fun projectRevision(): Revision = revision(projectDiskRevision, projectDocumentRevision)

    fun indexRevision(): Revision = revision(indexedDisk.get(), indexedDocuments.get())

    private fun revision(vfs: Long, documents: Long): Revision =
        Revision(vfs, roots.modificationCount, slangPsiRevision, documents)

    override fun dispose() = Unit

    data class Revision(val vfs: Long, val roots: Long, val psi: Long, val documents: Long)
}
