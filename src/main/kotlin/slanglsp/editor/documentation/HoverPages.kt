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
    private val markup = WeightedCache<MarkupKey, MarkupContent>(128 * 1024L, maxEntries = 32)
    private val loading = SharedAnalysis<MarkupKey, MarkupContent?>()
    private val rendering = SharedAnalysis<Key, NativeHoverDocumentation.Page?>()

    data class MarkupKey(
        val source: LiveSourceRevisions.Revision,
        val slangPsi: Long,
        val localEdits: Long,
        val includes: Long,
        val colors: DocumentationColors.Revision,
        val offset: Int,
    ) {
        fun matchesSourceInputs(current: MarkupKey): Boolean =
            source.copy(source = source.source.copy(vfs = current.source.source.vfs)) == current.source &&
                localEdits == current.localEdits && includes == current.includes
    }

    data class Key(val markup: MarkupKey, val layout: LayoutContext) {
        fun matchesSourceInputs(current: Key): Boolean =
            layout == current.layout && markup.matchesSourceInputs(current.markup)
    }

    fun key(file: VirtualFile, document: Document, client: LspClient, offset: Int, includes: Long): Key {
        val input = MarkupKey(
            sources.capture(file, document, client),
            projectSources.slangPsiRevision,
            localSources.modificationCount,
            includes,
            colors.revision().copy(scheme = sourceScheme(project, document)),
            offset,
        )
        return Key(input, layoutContext(project))
    }

    operator fun get(key: Key): NativeHoverDocumentation.Page? = pages[key]

    fun markup(key: Key, current: () -> Boolean, request: () -> MarkupContent?): MarkupContent? {
        val input = key.markup
        return markup[input] ?: loading.compute(input) {
            (markup[input] ?: request())?.also {
                if (current()) markup.put(input, it, 256L + 2L * it.value.orEmpty().length)
            }
        }
    }

    fun render(key: Key, current: () -> Boolean, build: () -> NativeHoverDocumentation.Page?): NativeHoverDocumentation.Page? {
        return get(key) ?: rendering.compute(key) {
            (get(key) ?: build())?.also {
                if (it.reusable && current()) pages.put(key, it, 256L + 2L * (it.html.length + it.externalUrl.orEmpty().length))
            }
        }
    }
}
