package slanglsp.editor.documentation

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.psi.util.PsiModificationTracker
import slanglsp.analysis.WeightedCache
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.LiveSourceRevisions

/** Repeated hovers can reuse the resolved shader-interface page while the live sources are unchanged. */
@Service(Service.Level.PROJECT)
internal class ShaderInterfaceHoverPages(project: Project) {
    private val sources = project.service<LiveSourceRevisions>()
    private val slangPsi = PsiModificationTracker.getInstance(project).forLanguage(SlangLanguage.INSTANCE)
    private val colors = service<DocumentationColors>()
    private val pages = WeightedCache<Key, NativeHoverDocumentation.Page>(256 * 1024L, maxEntries = 32)

    data class Key(
        val source: LiveSourceRevisions.Revision,
        val slangPsi: Long,
        val colors: DocumentationColors.Revision,
        val offset: Int,
    )

    fun key(file: VirtualFile, document: Document, client: LspClient, offset: Int): Key =
        Key(
            sources.capture(file, document, client),
            slangPsi.modificationCount,
            colors.revision(),
            offset,
        )

    operator fun get(key: Key): NativeHoverDocumentation.Page? = pages[key]

    fun put(key: Key, page: NativeHoverDocumentation.Page) {
        pages.put(key, page, 256L + 2L * (page.html.length + page.externalUrl.orEmpty().length))
    }
}
