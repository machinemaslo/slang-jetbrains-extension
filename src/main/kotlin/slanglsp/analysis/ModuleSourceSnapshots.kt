package slanglsp.analysis

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangFileType
import slanglsp.settings.project.ProjectSettings

/** Snapshots the closed set of source files contributing to the declaration's named module. */
internal object ModuleSourceSnapshots {
    data class Source(
        val file: PsiFile,
        val document: Document,
        val text: String = document.text,
        val stamp: Long = document.modificationStamp,
    ) {
        private val url = file.virtualFile.url

        fun isCurrent(): Boolean =
            file.isValid && file.virtualFile.isValid && file.virtualFile.url == url && document.modificationStamp == stamp

        fun isWritable(): Boolean = file.isWritable && document.isWritable
    }

    fun collect(
        origin: Source,
        settings: ProjectSettings.State = ProjectSettings.getInstance(origin.file.project).state,
    ): Map<VirtualFile, Source>? {
        val header = ModuleDirectives.header(origin.text) ?: return null
        return collect(origin, header, settings.sourceAnalysisSettings().additionalIncludePaths)
    }

    fun collect(origin: Source, header: ModuleDirectives.Header, includePaths: List<String?>): Map<VirtualFile, Source>? {
        val project = origin.file.project
        val file = origin.file.virtualFile
        if (!isProjectSource(project, file)) return null

        val root = if (header.primary) origin else findPrimary(project, header.name, unsavedFiles = null).source ?: return null
        return walk(root, origin, header.name, resolveSearchPaths(project, includePaths))?.takeIf { file in it }
    }

    /** Reuses completed primary lookups and include walks for one caller-validated revision. */
    class Discovery<T : Any>(
        private val project: Project,
        includePaths: List<String?>,
        private val unsavedFiles: Set<VirtualFile>,
        private val prepare: (Map<VirtualFile, Source>) -> T,
    ) {
        private class Module<T>(val files: Set<VirtualFile>, val data: T)
        private class PrimaryFile(val file: VirtualFile?)

        private val primaries = WeightedCache<String, PrimaryFile>(256)
        private val modules = WeightedCache<VirtualFile, Module<T>>(4L * 1024 * 1024, 32)
        private val searchPaths by lazy { resolveSearchPaths(project, includePaths) }

        @Synchronized
        fun collect(origin: Source, header: ModuleDirectives.Header): T? {
            val originFile = origin.file.virtualFile
            if (!isProjectSource(project, originFile)) {
                return null
            }
            var primary: Source? = null
            val rootFile = if (header.primary) {
                originFile
            } else {
                primaries[header.name]?.let { it.file ?: return null } ?: run {
                    val lookup = findPrimary(project, header.name, unsavedFiles)
                    if (lookup.cacheable) {
                        primaries.put(header.name, PrimaryFile(lookup.source?.file?.virtualFile), 1)
                    }
                    val found = lookup.source ?: return null
                    primary = found
                    found.file.virtualFile
                }
            }
            val module = modules[rootFile] ?: run {
                val root = if (header.primary) origin else primary ?: snapshot(project, rootFile) ?: return null
                val sources = walk(root, origin, header.name, searchPaths) ?: return null
                // Include source text and the maps used to access prepared sources by file or path.
                val bytes = 256L + sources.entries.sumOf { (file, source) ->
                    384L + 2L * file.path.length + 2L * source.text.length
                }
                Module(java.util.Set.copyOf(sources.keys), prepare(sources)).also { modules.put(rootFile, it, bytes) }
            }
            return module.data.takeIf { originFile in module.files }
        }
    }

    private fun resolveSearchPaths(project: Project, includePaths: List<String?>): List<VirtualFile> =
        project.findConfiguredIncludePaths(includePaths.asSequence().filterNotNull().map { it.replace('\\', '/') }).toList()

    private fun walk(
        root: Source,
        origin: Source,
        moduleName: String,
        searchPaths: List<VirtualFile>,
    ): Map<VirtualFile, Source>? {
        val project = origin.file.project
        val originFile = origin.file.virtualFile
        val sources = linkedMapOf(root.file.virtualFile to root)
        val pending = ArrayDeque<Source>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val source = pending.removeFirst()
            val parent = source.file.virtualFile.parent ?: return null
            val includes = ModuleDirectives.includeFileNames(source.text) ?: return null
            if (includes.isEmpty()) continue

            val directories = sequenceOf(parent) + searchPaths.asSequence()
            for (names in includes) {
                val file = names.asSequence().flatMap { path ->
                    if (path.startsWith('/')) {
                        sequenceOf(LocalFileSystem.getInstance().findFileByPath(path)).filterNotNull()
                    } else {
                        directories.mapNotNull { it.findFileByRelativePath(path) }
                    }
                }.filterNot { it.isDirectory }.distinct().singleOrNull() ?: return null
                if (file in sources) {
                    continue
                }
                val included = if (file == originFile) origin else snapshot(project, file) ?: return null
                val includedHeader = ModuleDirectives.header(included.text) ?: return null
                if (includedHeader.primary || includedHeader.name != moduleName) {
                    return null
                }
                sources[file] = included
                pending.add(included)
            }
        }
        return sources
    }

    private class PrimaryLookup(val source: Source?, val cacheable: Boolean)

    private fun findPrimary(project: Project, name: String, unsavedFiles: Set<VirtualFile>?): PrimaryLookup {
        val names = ModuleDirectives.sourceFileNames(name)
        val scope = GlobalSearchScope.projectScope(project)
        val slang = GlobalSearchScope.getScopeRestrictedByFileTypes(scope, SlangFileType)
        val files = names.asSequence().flatMap { FilenameIndex.getVirtualFilesByName(it, slang) }
        val unsaved = unsavedFiles ?: FileDocumentManager.getInstance().let { manager ->
            manager.unsavedDocuments.mapNotNull(manager::getFile).filter(scope::contains)
        }
        val documents = FileDocumentManager.getInstance()
        val psiManager = PsiManager.getInstance(project)
        var primary: Pair<PsiFile, Document>? = null
        var complete = true
        for (file in (files + unsaved.asSequence()).filter { it.name in names }.distinct()) {
            ProgressManager.checkCanceled()
            if (!isProjectSource(project, file)) continue

            val document = documents.getDocument(file)
            if (document == null) {
                complete = false
                continue
            }
            val header = ModuleDirectives.header(document.immutableCharSequence)
            if (header?.primary != true || header.name != name) continue

            val psi = psiManager.findFile(file)
            if (psi == null) {
                complete = false
                continue
            }
            // Two valid primaries prove ambiguity even if another candidate was unreadable.
            if (primary != null) return PrimaryLookup(null, cacheable = true)

            primary = psi to document
        }
        return PrimaryLookup(primary?.let { (psi, document) -> Source(psi, document) }, cacheable = complete)
    }

    private fun snapshot(project: Project, file: VirtualFile): Source? {
        if (!isProjectSource(project, file)) {
            return null
        }
        val psi = PsiManager.getInstance(project).findFile(file) ?: return null
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
        return Source(psi, document)
    }

    private fun isProjectSource(project: Project, file: VirtualFile): Boolean =
        file.isValid && file.isInLocalFileSystem && file.fileType === SlangFileType &&
            ProjectFileIndex.getInstance(project).isInContent(file) &&
            !file.`is`(VFileProperty.SYMLINK) && file.path == file.canonicalPath
}
