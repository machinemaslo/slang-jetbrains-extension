package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.UsageSearchContext
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.WeightedCache
import slanglsp.language.SlangFileType
import slanglsp.language.isAsciiIdentifier
import slanglsp.server.BuiltinFiles.BuiltinFile

/** Search hints only: unsaved documents may contain occurrences missing from the index. */
internal object IndexedSourceFiles {
    fun inProject(project: Project): Set<VirtualFile> = runReadActionBlocking {
        val scope = GlobalSearchScope.projectScope(project)
        projectFiles(scope, unsavedDocuments(scope).keys)
    }

    data class ProjectSearch(val files: Set<VirtualFile>, val candidates: Set<VirtualFile>)

    fun projectSearch(project: Project, name: String): ProjectSearch = runReadActionBlocking {
        val scope = GlobalSearchScope.projectScope(project)
        val unsaved = unsavedDocuments(scope)
        val candidates = withWord(project, scope, name, unsaved)
        ProjectSearch(projectFiles(scope, unsaved.keys), candidates)
    }

    private fun projectFiles(scope: GlobalSearchScope, unsaved: Set<VirtualFile>): Set<VirtualFile> {
        val files = FileTypeIndex.getFiles(SlangFileType, scope).toCollection(linkedSetOf())
        files.addAll(unsaved)
        files.removeIf { it is BuiltinFile }
        return files
    }

    fun withWord(
        project: Project,
        scope: SearchScope,
        name: String,
    ): Set<VirtualFile> = runReadActionBlocking {
        withWord(project, scope, name, unsavedDocuments(scope))
    }

    private fun withWord(
        project: Project,
        scope: SearchScope,
        name: String,
        unsaved: Map<VirtualFile, Document>,
    ): Set<VirtualFile> {
        val files = linkedSetOf<VirtualFile>()
        if (scope is LocalSearchScope) {
            for (element in scope.scope) {
                element.containingFile?.virtualFile?.let(files::add)
            }
        } else {
            val global = scope as? GlobalSearchScope ?: GlobalSearchScope.projectScope(project)
            processWordPosting(
                PsiSearchHelper.getInstance(project),
                GlobalSearchScope.getScopeRestrictedByFileTypes(global, SlangFileType),
                name,
            ) { files.add(it) }
        }

        for ((file, document) in unsaved) {
            if (file !in files && document.immutableCharSequence.contains(name)) {
                files.add(file)
            }
        }
        files.removeIf { !isSlangSource(it) }
        return files
    }

    /** Verify each file against all remaining names before opening the next posting. */
    fun processWordCandidates(
        project: Project,
        pending: Set<String>,
        source: VirtualFile,
        postings: WordPostings,
        verify: (VirtualFile) -> Boolean,
    ): Boolean {
        val projectScope = GlobalSearchScope.projectScope(project)
        val scope = GlobalSearchScope.getScopeRestrictedByFileTypes(projectScope, SlangFileType)
        val search = PsiSearchHelper.getInstance(project)
        // Retrying index postings must not redeliver files already verified for this search.
        val seen = hashSetOf(source)
        var approximateNames: List<String>? = null
        repeat(2) { attempt ->
            val (revision, unsaved) = runReadActionBlocking {
                wordIndexRevision(project) to unsavedDocuments(projectScope).keys
            }
            for (file in unsaved) {
                if (pending.isEmpty()) return true
                if (seen.add(file) && !verify(file)) return false
            }
            if (pending.isEmpty()) return true

            val entries = if (attempt == 0) revision?.let(postings::forRevision) else null
            // With approximate postings, a resolved name may still lead to a file
            // containing another pending name, including after an index retry.
            val requested = approximateNames ?: pending.toList().also { names ->
                if (revision == null || names.any { !it.isAsciiIdentifier() }) approximateNames = names
            }
            val exactPostings = approximateNames == null
            for (name in requested) {
                if (pending.isEmpty()) return true
                if (exactPostings && name !in pending) continue

                ProgressManager.checkCanceled()
                val files = wordPosting(search, scope, name, entries) ?: return false
                for (file in files) {
                    if (pending.isEmpty()) return true
                    if (exactPostings && name !in pending) break
                    ProgressManager.checkCanceled()
                    // Checking all remaining names here makes later postings skip this file.
                    if (seen.add(file) && !verify(file)) return false
                }
            }
            if (revision == null || runReadActionBlocking { wordIndexRevision(project) } == revision) return true
            // A source or indexing change can invalidate the postings. Retry only unresolved names.
        }
        return false
    }

    private fun wordPosting(
        search: PsiSearchHelper,
        scope: GlobalSearchScope,
        name: String,
        entries: WeightedCache<String, List<VirtualFile>>?,
    ): List<VirtualFile>? {
        entries?.get(name)?.let { return it }

        return runReadActionBlocking {
            val files = mutableListOf<VirtualFile>()
            val scanned = processWordPosting(search, scope, name) { files.add(it) }
            if (!scanned) return@runReadActionBlocking null

            if (entries != null && files.size <= MAX_FILES_PER_POSTING && files.all(VirtualFile::isInLocalFileSystem)) {
                entries.put(name, files, 192L + 2L * name.length + 16L * files.size)
            }
            files
        }
    }

    private fun processWordPosting(
        search: PsiSearchHelper,
        scope: GlobalSearchScope,
        name: String,
        consume: (VirtualFile) -> Unit,
    ): Boolean = try {
        search.processCandidateFilesForText(scope, UsageSearchContext.IN_CODE, true, name) { file ->
            if (isSlangSource(file)) {
                consume(file)
            }
            true
        }
    } catch (failure: IndexNotReadyException) {
        throw ProcessCanceledException(failure)
    }

    data class WordIndexRevision(
        val sources: ProjectSlangChanges.Revision,
        val dumbMode: Long,
        val structure: Long,
        val fileTypes: Long,
    )

    class WordPostings {
        private var revision: WordIndexRevision? = null
        private var entries = WeightedCache<String, List<VirtualFile>>(MAX_POSTING_BYTES)

        @Synchronized
        fun forRevision(revision: WordIndexRevision): WeightedCache<String, List<VirtualFile>> {
            if (this.revision != revision) {
                this.revision = revision
                // In-flight scans can finish with the old cache without populating the new revision.
                entries = WeightedCache(MAX_POSTING_BYTES)
            }
            return entries
        }
    }

    fun wordIndexRevision(project: Project): WordIndexRevision? {
        val indexing = DumbService.getInstance(project)
        if (indexing.isDumb) {
            return null
        }
        // The public search brings the index up to date for its scope. Reuse those postings
        // only while the project sources, membership and indexing mode remain current.
        return WordIndexRevision(
            project.service<ProjectSlangChanges>().projectRevision(),
            indexing.modificationTracker.modificationCount,
            VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount,
            service<LocalSourceChanges>().fileTypeRevision,
        )
    }

    /** Enumerate current unsaved Slang buffers under a read action. */
    private fun unsavedDocuments(scope: SearchScope): Map<VirtualFile, Document> = buildMap {
        val documents = FileDocumentManager.getInstance()
        for (document in documents.unsavedDocuments) {
            ProgressManager.checkCanceled()
            val file = documents.getFile(document) ?: continue
            if (scope.contains(file) && isSlangSource(file)) {
                put(file, document)
            }
        }
    }

    private fun isSlangSource(file: VirtualFile): Boolean =
        file.isValid && file !is BuiltinFile && file.fileType === SlangFileType
}

private const val MAX_FILES_PER_POSTING = 4096
private const val MAX_POSTING_BYTES = 512L * 1024
