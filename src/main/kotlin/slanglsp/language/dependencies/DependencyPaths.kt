package slanglsp.language.dependencies

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import slanglsp.analysis.findConfiguredIncludePaths
import slanglsp.compiler.WorkspaceSearchPaths
import slanglsp.settings.project.SourceAnalysisSettings

internal class DependencyPaths(private val project: Project, settings: SourceAnalysisSettings) {
    private val fileSystem = LocalFileSystem.getInstance()
    private val configured by lazy(LazyThreadSafetyMode.NONE) {
        project.findConfiguredIncludePaths(settings.additionalIncludePaths.asSequence().filterNotNull())
            .filter(VirtualFile::isDirectory).toList()
    }
    private val base by lazy(LazyThreadSafetyMode.NONE) {
        if (settings.inheritProjectSettings) project.basePath?.let(fileSystem::findFileByPath) else null
    }
    private val workspace by lazy(LazyThreadSafetyMode.NONE) {
        if (settings.enableSearchingSubDirectoriesOfWorkspace) {
            project.service<WorkspaceSearchPaths>().get().toHashSet()
        } else {
            emptySet()
        }
    }
    private val implicit = mutableMapOf<String, List<VirtualFile>>()

    fun resolve(source: VirtualFile, reference: DependencyReference): VirtualFile? {
        val system = reference.kind == DependencyKind.SYSTEM_HEADER
        // Try a spelling across the search path before falling back to the hyphenated module name.
        for (path in reference.paths()) {
            if (FileUtil.isAbsolute(path)) {
                fileSystem.findFileByPath(path)?.takeUnless(VirtualFile::isDirectory)?.let { return it }
                continue
            }
            if (!system) source.parent?.lookup(path)?.let { return it }
            configured.firstNotNullOfOrNull { it.lookup(path) }?.let { return it }
            if (system) source.parent?.lookup(path)?.let { return it }
            base?.lookup(path)?.let { return it }
            // Inferred workspace directories have no explicit priority. Don't guess between duplicates.
            val matches = implicit.getOrPut(path) { workspaceMatches(path).distinct().take(2).toList() }
            if (matches.isNotEmpty()) return matches.singleOrNull()
        }
        return null
    }

    private fun workspaceMatches(path: String): Sequence<VirtualFile> {
        if (workspace.isEmpty()) return emptySequence()
        val parts = path.split('/')
        if (!SystemInfo.isFileSystemCaseSensitive || parts.any { it.isEmpty() || it == "." || it == ".." }) {
            return workspace.asSequence().mapNotNull { fileSystem.findFileByPath(it)?.lookup(path) }
        }

        // A large transitive walk should not probe every workspace directory for every module.
        val candidates = FilenameIndex.getVirtualFilesByName(parts.last(), GlobalSearchScope.projectScope(project))
        return candidates.asSequence().filter { file ->
            ProgressManager.checkCanceled()
            var root = file
            repeat(parts.size) { root = root.parent ?: return@filter false }
            root.path in workspace && root.lookup(path) == file
        }
    }

    private fun VirtualFile.lookup(path: String): VirtualFile? {
        ProgressManager.checkCanceled()
        return findFileByRelativePath(path)?.takeUnless(VirtualFile::isDirectory)
    }
}
