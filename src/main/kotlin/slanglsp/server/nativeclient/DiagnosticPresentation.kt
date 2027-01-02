package slanglsp.server.nativeclient

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.openapi.util.TextRange
import com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import org.eclipse.lsp4j.Diagnostic
import slanglsp.build.validation.SourceDiagnostics
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

internal object DiagnosticPresentation : LspDiagnosticsSupport() {
    override fun createAnnotation(
        holder: AnnotationHolder,
        diagnostic: Diagnostic,
        textRange: TextRange,
        quickFixes: List<IntentionAction>,
    ) {
        val file = holder.currentAnnotationSession.file
        val source = file.virtualFile
        if (source != null && file.project.getServiceIfCreated(SourceDiagnostics::class.java)?.issues(source) != null &&
            file.project.getServiceIfCreated(DiagnosticNotifications::class.java)?.obsolete(source, diagnostic) == true
        ) return
        val declaration = if (diagnostic.code?.right == EXPERIMENTAL_EXTENSION_DIAGNOSTIC) {
            extensionKeyword(file, textRange.startOffset)
        } else {
            null
        }
        super.createAnnotation(holder, diagnostic, declaration ?: textRange, quickFixes)
    }

    private fun extensionKeyword(file: PsiFile, offset: Int): TextRange? {
        val documents = PsiDocumentManager.getInstance(file.project)
        val document = documents.getDocument(file) ?: return null
        if (!documents.isCommitted(document)) return null

        // slangd anchors the disabled-feature warning at the target expression, after the keyword.
        val target = file.findElementAt(offset)?.takeIf { it.textOffset == offset } ?: return null
        if (target.textMatches("__func_extension")) return target.textRange

        val previous = target.adjacentCodeToken(forward = false) ?: return null
        val keyword = if (previous.textMatches(">")) {
            previous.matchingCodeDelimiter(">", "<", forward = false, limit = 128)?.adjacentCodeToken(forward = false)
        } else {
            previous
        }
        return keyword?.takeIf { it.textMatches("__func_extension") }?.textRange
    }

    private const val EXPERIMENTAL_EXTENSION_DIAGNOSTIC = 30131
}
