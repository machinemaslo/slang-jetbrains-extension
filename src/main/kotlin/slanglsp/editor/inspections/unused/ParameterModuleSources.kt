package slanglsp.editor.inspections.unused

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
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import slanglsp.language.SlangFileType
import slanglsp.settings.project.ProjectSettings

/** Snapshots the closed set of source files contributing to the declaration's named module. */
internal object ParameterModuleSources {
    data class Source(val file: PsiFile, val document: Document) {
        val text: String = document.text
        private val stamp = document.modificationStamp
        private val url = file.virtualFile.url

        fun isCurrent(): Boolean =
            file.isValid && file.virtualFile.isValid && file.virtualFile.url == url && document.modificationStamp == stamp

        fun isWritable(): Boolean = file.isWritable && document.isWritable
    }

    fun collect(origin: Source): Map<VirtualFile, Source>? {
        val project = origin.file.project
        val originFile = origin.file.virtualFile
        if (!isProjectSource(project, originFile)) {
            return null
        }
        val header = UnusedParameterRemoval.moduleHeader(origin.text) ?: return null
        val root = if (header.primary) {
            origin
        } else {
            findPrimary(project, header.path) ?: return null
        }
        val module = UnusedParameterRemoval.moduleHeader(root.text) ?: return null
        val sources = linkedMapOf(root.file.virtualFile to root)
        val pending = ArrayDeque<Source>()
        pending.add(root)
        val settings = ProjectSettings.getInstance(project).getState()
        val searchPaths = settings.additionalIncludePaths.filterNotNull().mapNotNull {
            LocalFileSystem.getInstance().findFileByPath(it.replace('\\', '/'))
        }
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val source = pending.removeFirst()
            val parent = source.file.virtualFile.parent ?: return null
            for (include in UnusedParameterRemoval.includes(source.text) ?: return null) {
                val choices = include.fileNames().flatMap { path ->
                    if (path.startsWith('/')) {
                        listOfNotNull(LocalFileSystem.getInstance().findFileByPath(path))
                    } else {
                        (listOf(parent) + searchPaths).mapNotNull { it.findFileByRelativePath(path) }
                    }
                }.filterNot { it.isDirectory }.distinct()
                val file = choices.singleOrNull() ?: return null
                if (file in sources) {
                    continue
                }
                val included = if (file == originFile) origin else snapshot(project, file) ?: return null
                val includedHeader = UnusedParameterRemoval.moduleHeader(included.text) ?: return null
                if (includedHeader.primary || includedHeader.path.identity != module.path.identity) {
                    return null
                }
                sources[file] = included
                pending.add(included)
            }
        }
        return sources.takeIf { originFile in it }
    }

    private fun findPrimary(project: Project, path: UnusedParameterRemoval.ModulePath): Source? {
        val names = path.fileNames().map { it.substringAfterLast('/') }.toSet()
        val scope = GlobalSearchScope.projectScope(project)
        val files = FileTypeIndex.getFiles(SlangFileType, scope)
        val manager = FileDocumentManager.getInstance()
        val unsaved = manager.unsavedDocuments.mapNotNull(manager::getFile).filter(scope::contains)
        return (files + unsaved).distinct().filter { it.name in names }.mapNotNull { file ->
            ProgressManager.checkCanceled()
            val source = snapshot(project, file) ?: return@mapNotNull null
            val header = UnusedParameterRemoval.moduleHeader(source.text)
            source.takeIf { header?.primary == true && header.path.identity == path.identity }
        }.singleOrNull()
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
