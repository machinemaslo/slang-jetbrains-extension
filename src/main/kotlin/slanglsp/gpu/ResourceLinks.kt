package slanglsp.gpu

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex

@Service(Service.Level.PROJECT)
internal class ResourceLinks(private val project: Project) {
    private data class Snapshot(
        val stamp: Long,
        val roots: Long,
        val structure: Long,
        val files: Map<String, VirtualFile>,
        val graph: ResourceGraph,
    )

    @Volatile private var cached: Snapshot? = null

    fun targets(file: PsiFile): Map<Int, Set<Link>> {
        val source = file.virtualFile ?: return emptyMap()
        if (DumbService.isDumb(project) || ApplicationManager.getApplication().isDispatchThread) return emptyMap()
        val path = source.path
        val index = FileBasedIndex.getInstance()
        val stamp = index.getIndexModificationStamp(resourceIndex, project)
        val roots = ProjectRootModificationTracker.getInstance(project).modificationCount
        val structure = VirtualFileManager.getInstance().structureModificationCount
        val previous = cached
        if (previous != null && previous.stamp == stamp && previous.roots == roots) {
            if (previous.structure == structure) return previous.graph.targets(path)
            // A rename can change a trace-relative path without changing indexed contents.
            if (previous.files.all { (key, target) -> target.isValid && target.path == key }) {
                cached = previous.copy(structure = structure)
                return previous.graph.targets(path)
            }
        }
        val files = hashMapOf<String, VirtualFile>()
        val facts = hashMapOf<String, List<Fact>>()
        index.processValues(resourceIndex, RESOURCE_KEY, null, { target, rows ->
            ProgressManager.checkCanceled()
            files[target.path] = target
            facts[target.path] = rows
            true
        }, GlobalSearchScope.projectScope(project))
        val graph = ResourceGraph(facts)
        cached = Snapshot(stamp, roots, structure, files, graph)
        return graph.targets(path)
    }

    fun file(endpoint: Endpoint): VirtualFile? = cached?.files?.get(endpoint.path)?.takeIf { it.isValid }
}
