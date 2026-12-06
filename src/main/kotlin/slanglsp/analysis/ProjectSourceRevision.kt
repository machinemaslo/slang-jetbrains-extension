package slanglsp.analysis

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.util.PsiModificationTracker

/** Revisions of saved and unsaved sources and their project membership. */
internal data class ProjectSourceRevision(val vfs: Long, val roots: Long, val psi: Long, val documents: Long)

internal fun projectSourceRevision(project: Project): ProjectSourceRevision =
    ProjectSourceRevision(
        VirtualFileManager.getInstance().modificationCount,
        ProjectRootModificationTracker.getInstance(project).modificationCount,
        PsiModificationTracker.getInstance(project).modificationCount,
        service<LocalSourceChanges>().modificationCount,
    )
