package slanglsp.gpu

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import java.util.concurrent.ConcurrentHashMap
import slanglsp.renderdoc.CaptureRegistry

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
    private val runtime = project.service<RuntimeIndex>()
    private val registry = project.service<CaptureRegistry>()
    private class Combined(val file: RuntimeFile, val graph: ResourceGraph, val links: Map<Int, Set<Link>>)
    private val combined = ConcurrentHashMap<String, Combined>()

    private fun targets(graph: ResourceGraph, path: String, observed: RuntimeFile?): Map<Int, Set<Link>> {
        val static = graph.targets(path)
        if (observed == null || observed.links.isEmpty()) return static
        if (static.isEmpty()) return observed.links
        combined[path]?.takeIf { it.file === observed && it.graph === graph }?.let { return it.links }
        val result = static.toMutableMap()
        for ((offset, links) in observed.links) {
            val others = static[offset].orEmpty().filterNot { candidate ->
                links.any { it.verified && it.target == candidate.target }
            }
            result[offset] = links + others
        }
        combined[path] = Combined(observed, graph, result)
        return result
    }

    fun targets(file: PsiFile): Map<Int, Set<Link>> {
        val links = allTargets(file)
        if (registry.state.probable || links.isEmpty()) return links
        return links.mapValues { (_, rows) -> rows.filterTo(linkedSetOf()) { it.verified } }
            .filterValues { it.isNotEmpty() }
    }

    private fun allTargets(file: PsiFile): Map<Int, Set<Link>> {
        val source = file.virtualFile ?: return emptyMap()
        val path = source.path
        val observed = runtime.file(path)
        if (DumbService.isDumb(project) || ApplicationManager.getApplication().isDispatchThread) {
            return observed?.links.orEmpty()
        }
        val index = FileBasedIndex.getInstance()
        val stamp = index.getIndexModificationStamp(resourceIndex, project)
        val roots = ProjectRootModificationTracker.getInstance(project).modificationCount
        val structure = VirtualFileManager.getInstance().structureModificationCount
        val previous = cached
        if (previous != null && previous.stamp == stamp && previous.roots == roots) {
            if (previous.structure == structure) return targets(previous.graph, path, observed)
            // A rename can change a trace-relative path without changing indexed contents.
            if (previous.files.all { (key, target) -> target.isValid && target.path == key }) {
                cached = previous.copy(structure = structure)
                return targets(previous.graph, path, observed)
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
        combined.clear()
        cached = Snapshot(stamp, roots, structure, files, graph)
        return targets(graph, path, observed)
    }

    fun file(endpoint: Endpoint): VirtualFile? =
        (runtime.file(endpoint.path)?.file ?: cached?.files?.get(endpoint.path))?.takeIf { it.isValid }
}
