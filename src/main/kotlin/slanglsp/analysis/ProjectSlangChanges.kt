package slanglsp.analysis

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import java.util.concurrent.atomic.AtomicLong
import slanglsp.language.SlangLanguage

/** Revisions for analyses that read the project overlay or the broader declaration-index scope. */
@Service(Service.Level.PROJECT)
internal class ProjectSlangChanges(private val project: Project) : Disposable {
    private val psi = PsiModificationTracker.getInstance(project).forLanguage(SlangLanguage.INSTANCE)
    private val files = ProjectFileIndex.getInstance(project)
    private val roots = ProjectRootModificationTracker.getInstance(project)
    private val projectDocuments = AtomicLong()
    private val indexedDocuments = AtomicLong()

    init {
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
    }

    val projectDocumentRevision: Long get() = projectDocuments.get()
    val slangPsiRevision: Long get() = psi.modificationCount

    fun projectRevision(): Revision = revision(projectDocumentRevision)

    fun indexRevision(): Revision = revision(indexedDocuments.get())

    private fun revision(documents: Long): Revision =
        Revision(VirtualFileManager.getInstance().modificationCount, roots.modificationCount, slangPsiRevision, documents)

    override fun dispose() = Unit

    data class Revision(val vfs: Long, val roots: Long, val psi: Long, val documents: Long)
}
