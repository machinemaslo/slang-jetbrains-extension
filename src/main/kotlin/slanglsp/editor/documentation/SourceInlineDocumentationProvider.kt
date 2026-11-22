package slanglsp.editor.documentation

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.InlineDocumentation
import com.intellij.platform.backend.documentation.InlineDocumentationProvider
import com.intellij.psi.PsiFile

@Suppress("UnstableApiUsage") // The native editor renderer exposes its inline items through this API.
internal class SourceInlineDocumentationProvider : InlineDocumentationProvider {
    override fun inlineDocumentationItems(file: PsiFile): Collection<Item> {
        if (!SourceDocumentation.isSlang(file)) {
            return emptyList()
        }
        return buildList {
            var leaf = file.firstChild
            while (leaf != null) {
                ProgressManager.checkCanceled()
                SourceDocumentation.atComment(leaf)?.let { add(Item(file, it)) }
                leaf = leaf.nextSibling
            }
        }
    }

    override fun findInlineDocumentation(file: PsiFile, textRange: TextRange): Item? {
        if (!SourceDocumentation.isSlang(file)) {
            return null
        }
        val leaf = file.findElementAt(textRange.startOffset) ?: return null
        return SourceDocumentation.atComment(leaf)?.takeIf { it.range == textRange }?.let { Item(file, it) }
    }

    class Item(private val file: PsiFile, private val comment: SourceDocumentation.Comment) : InlineDocumentation {
        val range: TextRange get() = comment.range

        val ownerRange: TextRange? get() = comment.owner

        fun html(): String = SourceDocumentation.render(file.project, comment.body)

        fun target(): DocumentationTarget? = ownerRange?.let {
            NativeDocumentationTargetProvider().documentationTargets(file, it.startOffset).firstOrNull()
        }

        override fun getDocumentationRange(): TextRange = range

        override fun getDocumentationOwnerRange(): TextRange? = ownerRange

        override fun renderText(): String = html()

        override fun getOwnerTarget(): DocumentationTarget? = target()
    }
}
