package slanglsp.editor.documentation

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import org.eclipse.lsp4j.MarkupContent
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.SharedAnalysis
import slanglsp.analysis.WeightedCache
import slanglsp.highlighting.sourceScheme
import slanglsp.server.nativeclient.LiveSourceRevisions

/** Share hover and its enrichment while the source and presentation are current. */
@Service(Service.Level.PROJECT)
internal class HoverPages(private val project: Project) {
    private val sources = project.service<LiveSourceRevisions>()
    private val projectSources = project.service<ProjectSlangChanges>()
    private val localSources = service<LocalSourceChanges>()
    private val colors = service<DocumentationColors>()
    private val pages = WeightedCache<Key, NativeHoverDocumentation.Page>(256 * 1024L, maxEntries = 32)
    private val markup = WeightedCache<Key, MarkupContent>(128 * 1024L, maxEntries = 32)
    private val loading = SharedAnalysis<Key, MarkupContent?>()
    private val rendering = SharedAnalysis<Key, NativeHoverDocumentation.Page?>()

    data class Key(
        val source: LiveSourceRevisions.Revision,
        val slangPsi: Long,
        val localEdits: Long,
        val includes: Long,
        val colors: DocumentationColors.Revision,
        val offset: Int,
    ) {
        fun matchesSourceInputs(current: Key): Boolean =
            source.copy(source = source.source.copy(vfs = current.source.source.vfs)) == current.source &&
                localEdits == current.localEdits && includes == current.includes
    }

    fun key(file: VirtualFile, document: Document, client: LspClient, offset: Int, includes: Long): Key =
        Key(
            sources.capture(file, document, client),
            projectSources.slangPsiRevision,
            localSources.modificationCount,
            includes,
            colors.revision().copy(scheme = sourceScheme(project, document)),
            offset,
        )

    operator fun get(key: Key): NativeHoverDocumentation.Page? = pages[key]?.takeIf { page ->
        // Recipe changes do not invalidate server markup or target-independent pages.
        page.implicitEntry?.usesDefaultPushConstants(project)?.let { it == page.showsDefaultStorage } ?: true
    }

    fun markup(key: Key, current: () -> Boolean, request: () -> MarkupContent?): MarkupContent? {
        return markup[key] ?: loading.compute(key) {
            (markup[key] ?: request())?.also {
                if (current()) markup.put(key, it, 256L + 2L * it.value.orEmpty().length)
            }
        }
    }

    fun render(key: Key, current: () -> Boolean, build: () -> NativeHoverDocumentation.Page?): NativeHoverDocumentation.Page? {
        return pages[key] ?: rendering.compute(key) {
            (get(key) ?: build())?.also {
                if (it.reusable && current()) pages.put(key, it, 256L + 2L * (it.html.length + it.externalUrl.orEmpty().length))
            }
        }
    }
}
