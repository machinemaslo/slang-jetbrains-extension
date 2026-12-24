package slanglsp.editor.navigation

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.tree.IElementType
import java.time.Duration
import java.util.concurrent.CompletionException
import slanglsp.analysis.AnalysisDeadline
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken

/** Slang-only declaration/usage navigation, leaving other languages to their own handlers. */
class SymbolDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(source: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
        val file = source?.containingFile ?: return null
        if (file.language !== SlangLanguage.INSTANCE) {
            return null
        }

        val type = navigationType(source)
        if (type !== SlangLexer.MODULE_NAME &&
            type !== SlangLexer.BUILTIN_TYPE &&
            type !== SlangLexer.TYPE &&
            type !== SlangLexer.FUNCTION &&
            type !== SlangLexer.VARIABLE) {
            return null
        }

        // IntelliJ calls this same provider for every Ctrl/Cmd-mouse move. Give it a
        // local target now; only activating the link requires the language server.
        if (editor != null && editor.project == source.project && source.isPhysical &&
            file.virtualFile?.isInLocalFileSystem == true) {
            return arrayOf(DeferredNavigationTarget(source, offset, editor, this))
        }

        return resolveTargets(source, offset, editor)
    }

    internal fun resolveTargets(source: PsiElement, offset: Int, editor: Editor?): Array<PsiElement> {
        val site = runReadActionBlocking {
            if (!source.isValid) {
                return@runReadActionBlocking null
            }

            val type = navigationType(source)
            val position = when {
                type !== SlangLexer.MODULE_NAME -> offset
                source.node?.elementType === SlangLexer.STRING -> source.textRange.startOffset + 1
                // slangd resolves a dotted module path at its final component.
                else -> source.textRange.endOffset - 1
            }
            type to position
        } ?: return PsiElement.EMPTY_ARRAY

        val (type, position) = site
        if (type === SlangLexer.VARIABLE) {
            val producers = runReadActionBlocking { verifiedTargets(source, producer = true) }
            if (producers.isNotEmpty()) return producers.toTypedArray()
        }
        val targets = try {
            AnalysisDeadline.open(Duration.ofMillis(500)).use {
                definitions(source, position)
            }
        } catch (unavailable: CompletionException) {
            Logger.getInstance(javaClass).debug("Definition unavailable", unavailable)
            return PsiElement.EMPTY_ARRAY
        }

        if (targets.isEmpty()) {
            compilerDefinition(source)?.let { return arrayOf(it) }
        }

        return runReadActionBlocking {
            when {
                !source.isValid -> PsiElement.EMPTY_ARRAY
                type === SlangLexer.MODULE_NAME -> targets.mapNotNull { it.containingFile }.distinct().toTypedArray()
                targets.any { !isSource(it, source, offset) } -> targets
                type === SlangLexer.BUILTIN_TYPE -> PsiElement.EMPTY_ARRAY
                else -> arrayOf(UsageNavigationTarget(source, editor))
            }
        }
    }

    private fun compilerDefinition(source: PsiElement): PsiElement? {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread || application.isReadAccessAllowed) return null

        val project = source.project
        val origin = runReadActionBlocking {
            if (!source.isValid || !isSlangIdentifier(source)) return@runReadActionBlocking null

            val file = source.containingFile.virtualFile?.takeIf { it.isInLocalFileSystem }
                ?: return@runReadActionBlocking null
            val document = FileDocumentManager.getInstance().getDocument(file) ?: return@runReadActionBlocking null
            CompilerOrigin(
                CompilerBindingProbe.Site(file, source.textOffset), document.immutableCharSequence, source.text,
                CompilerBindingProbe.Snapshot(project),
            )
        } ?: return null

        val binding = try {
            AnalysisDeadline.open(Duration.ofSeconds(2)).use {
                CompilerBindingProbe.resolveUse(project, origin.site, origin.text, origin.name)
            }
        } catch (_: IndexNotReadyException) {
            return null
        } ?: return null

        return runReadActionBlocking {
            if (!origin.snapshot.isCurrent(project)) return@runReadActionBlocking null

            val file = PsiManager.getInstance(project).findFile(binding.file) ?: return@runReadActionBlocking null
            val range = TextRange.from(binding.offset, origin.name.length)
            object : NavigationPsiElement(file, range) {
                // Deferred navigation consumes the computed target later, on the EDT.
                override fun isValid(): Boolean = super.isValid() && runReadActionBlocking { origin.snapshot.isCurrent(project) }
            }
        }
    }

    private data class CompilerOrigin(
        val site: CompilerBindingProbe.Site,
        val text: CharSequence,
        val name: String,
        val snapshot: CompilerBindingProbe.Snapshot,
    )

    fun definitions(source: PsiElement, offset: Int): Array<PsiElement> {
        val (file, document) = runReadActionBlocking {
            val file = source.containingFile ?: return@runReadActionBlocking null
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file)
                ?: return@runReadActionBlocking null
            file to document
        } ?: return PsiElement.EMPTY_ARRAY

        return UsageSearch.definitions(file, document, offset)
            .mapNotNull { NavigationTargets.toPsiElement(it, file.project) }
            .toTypedArray<PsiElement>()
    }

    private fun navigationType(source: PsiElement): IElementType? {
        val type = source.node?.elementType
        if (type === SlangLexer.STRING && source.text.startsWith('"')) {
            val keyword = source.adjacentCodeToken(forward = false)
            if (keyword?.node?.elementType === SlangLexer.KEYWORD && keyword.textMatches("implementing")) {
                return SlangLexer.MODULE_NAME
            }
        }
        return type
    }
}

private fun isSource(target: PsiElement, source: PsiElement, offset: Int): Boolean {
    val targetFile = target.containingFile
    val sourceFile = source.containingFile
    val sameFile =
        targetFile === sourceFile ||
            (targetFile != null &&
                sourceFile != null &&
                targetFile.virtualFile != null &&
                targetFile.virtualFile == sourceFile.virtualFile)

    return sameFile && target.textRange?.containsOffset(offset) == true
}
