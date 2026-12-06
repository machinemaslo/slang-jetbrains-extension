package slanglsp.editor.completion

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import java.lang.ref.SoftReference

/** Reuses just the distinct names, without caching declaration postings or PSI. */
internal class ExportNames(private val project: Project) {
    private data class Revision(val index: Long, val roots: Long)
    private class Cached(val revision: Revision, val names: SoftReference<ExportNameCatalog<String>>?)

    @Volatile private var cached: Cached? = null

    fun matching(
        index: FileBasedIndex,
        workspace: GlobalSearchScope,
        query: ExportNameQuery,
    ): Set<String> {
        val revision = Revision(
            index.getIndexModificationStamp(moduleExportsIndex, project),
            ProjectRootModificationTracker.getInstance(project).modificationCount,
        )
        val previous = cached?.takeIf { it.revision == revision }
        previous?.names?.get()?.let { catalog ->
            return buildSet {
                catalog.forEachCandidate(query) { name -> if (query.accepts(name)) add(name) }
            }
        }

        // Very large dictionaries still stream keys without growing a project cache or scanning twice.
        var names = if (previous != null && previous.names == null) null else ArrayList<String>()
        var bytes = EXPORT_CATALOG_OVERHEAD_BYTES
        val matches = linkedSetOf<String>()
        index.processAllKeys(moduleExportsIndex, { name ->
            ProgressManager.checkCanceled()
            if (name != EXPORTING_FILE_KEY) {
                if (query.passesMask(name) && query.accepts(name)) matches.add(name)
                names?.let { collected ->
                    // Include the String, its backing data, the list slot and the character postings.
                    bytes += 72L + 2L * name.length
                    if (bytes <= MAX_CACHE_BYTES) collected.add(name) else names = null
                }
            }
            true
        }, workspace, null)
        cached = Cached(revision, names?.let { SoftReference(ExportNameCatalog(it) { name -> name }) })
        return matches
    }
}

private const val MAX_CACHE_BYTES = 8L * 1024 * 1024
