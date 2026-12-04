package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.SearchScope
import slanglsp.language.SlangFileType
import slanglsp.server.BuiltinFiles.BuiltinFile

/** Search hints only: unsaved documents may contain occurrences missing from the index. */
internal object IndexedSourceFiles {
    fun inProject(project: Project): Set<VirtualFile> = runReadActionBlocking {
        val scope = GlobalSearchScope.projectScope(project)
        val files = FileTypeIndex.getFiles(SlangFileType, scope).toCollection(linkedSetOf())
        val documents = FileDocumentManager.getInstance()
        for (document in documents.unsavedDocuments) {
            val file = documents.getFile(document)
            if (file != null && scope.contains(file) && file.fileType === SlangFileType) {
                files.add(file)
            }
        }
        files.removeIf { it is BuiltinFile }
        files
    }

    fun withWord(project: Project, scope: SearchScope, name: String): Set<VirtualFile> = runReadActionBlocking {
        val files = linkedSetOf<VirtualFile>()
        if (scope is LocalSearchScope) {
            for (element in scope.scope) {
                element.containingFile?.virtualFile?.let(files::add)
            }
        } else {
            val global = scope as? GlobalSearchScope ?: GlobalSearchScope.projectScope(project)
            PsiSearchHelper.getInstance(project).processAllFilesWithWord(
                name,
                GlobalSearchScope.getScopeRestrictedByFileTypes(global, SlangFileType),
                { psi ->
                    psi?.virtualFile?.let(files::add)
                    true
                },
                true,
            )
        }

        val documents = FileDocumentManager.getInstance()
        for (document in documents.unsavedDocuments) {
            val file = documents.getFile(document)
            if (file != null && scope.contains(file) && document.text.contains(name)) {
                files.add(file)
            }
        }
        files.removeIf { !it.isValid || it is BuiltinFile || it.fileType !== SlangFileType }
        files
    }
}
