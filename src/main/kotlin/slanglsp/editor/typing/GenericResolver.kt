package slanglsp.editor.typing

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.language.SourceEdit
import slanglsp.language.generics.GenericContext
import slanglsp.language.generics.GenericDocuments
import slanglsp.language.generics.genericSymbolKey

/** Indexed, local declaration lookup: typing never waits for a language-server request. */
internal object GenericResolver {
    private val indexedContext = Key.create<IndexedContext>("slang.generics.indexed")

    fun context(editor: Editor): GenericContext {
        val snapshot = service<GenericDocuments>().snapshot(editor.document)
        return withIndex(editor.project, snapshot.source.context, snapshot)
    }

    fun committed(file: PsiFile): GenericContext =
        withIndex(file.project, service<GenericDocuments>().committed(file))

    @JvmStatic
    fun parsed(document: Document): GenericContext = service<GenericDocuments>().parsed(document)

    fun context(editor: Editor, text: CharSequence, edit: SourceEdit): GenericContext {
        val parsed = service<GenericDocuments>().speculative(editor.document, text, edit)
        return withIndex(editor.project, parsed)
    }

    private fun withIndex(
        project: Project?,
        parsed: GenericContext,
        live: GenericDocuments.Snapshot? = null,
    ): GenericContext {
        if (project == null || project.isDisposed || project.isDefault || parsed.imports().isEmpty()) {
            return parsed
        }

        val dumb = DumbService.getInstance(project)
        if (dumb.isDumb) return parsed

        if (live == null) return IndexedContext(project, parsed).context

        // The live snapshot includes the document revision and its imports. Track the inputs
        // to indexed lookup here; the actual query brings the index up to date if needed.
        val sources = project.service<ProjectSlangChanges>()
        while (true) {
            val previous = live.getUserData(indexedContext)
            val revision = LookupRevision(sources.indexRevision(), dumb.modificationTracker.modificationCount)
            if (previous != null && previous.matches(project, revision)) return previous.context

            val current = IndexedContext(project, parsed, revision, live)
            if (live.replace(indexedContext, previous, current)) return current.context
        }
    }

    private data class LookupRevision(val sources: ProjectSlangChanges.Revision, val indexing: Long)

    private class IndexedContext(
        project: Project,
        parsed: GenericContext,
        private val revision: LookupRevision? = null,
        live: GenericDocuments.Snapshot? = null,
    ) {
        private val project = WeakReference(project)
        private val live = live?.let(::WeakReference)
        private val imports = parsed.imports()
        private val resolved = ConcurrentHashMap<String, Boolean>()

        @Volatile
        private var reusable = true

        val context = parsed.withExternalLookup(::isGeneric)

        fun matches(project: Project, revision: LookupRevision): Boolean =
            reusable && this.project.get() === project && this.revision == revision

        private fun isGeneric(name: String, owner: String?): Boolean {
            val symbol = genericSymbolKey(owner, name)
            return try {
                resolved.getOrPut(symbol) {
                    val project = this.project.get() ?: return false
                    val index = FileBasedIndex.getInstance()
                    val scope = GlobalSearchScope.allScope(project)
                    imports.any { module ->
                        // Stop as soon as the index finds a declaration in scope.
                        !index.processValues(
                            GenericDeclarations.NAME, GenericDeclarations.key(module, symbol), null, { _, _ -> false }, scope,
                        )
                    }
                }
            } catch (_: IndexNotReadyException) {
                // Pairing may use this fallback. Drop the wrapper before those results can be reused.
                reusable = false
                live?.get()?.replace(indexedContext, this, null)
                false
            }
        }
    }
}
