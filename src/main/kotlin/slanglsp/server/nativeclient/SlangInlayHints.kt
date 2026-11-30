package slanglsp.server.nativeclient

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.customization.LspInlayHintSupport
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import slanglsp.editor.inlay.shouldLabelArgument
import slanglsp.server.protocol.protocolOffset
import slanglsp.settings.project.ProjectSettings

internal class SlangInlayHints(private val project: Project) : LspInlayHintSupport() {
    override fun shouldAskServerForInlayHints(file: VirtualFile): Boolean =
        !ProjectSettings.getInstance(project).inlayHintsOnControl && super.shouldAskServerForInlayHints(file)

    override fun shouldDisplayInlayHint(file: VirtualFile, inlayHint: InlayHint): Boolean {
        if (ProjectSettings.getInstance(project).inlayHintsOnControl) {
            return false
        }
        val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return true
        return shouldShowSlangHint(document.immutableCharSequence, document.protocolOffset(inlayHint.position), inlayHint)
    }
}

internal fun InlayHint.labelText(): String? =
    label?.let { if (it.isLeft) it.left else it.right?.joinToString("") { part -> part.value } }

internal fun shouldShowSlangHint(source: CharSequence, offset: Int, hint: InlayHint): Boolean {
    if (hint.kind != InlayHintKind.Parameter) {
        return true
    }
    // Keep slangd's explicit out/inout/ref markers; these convey more than the parameter name.
    val name = hint.labelText()?.trim()?.removeSuffix(":")?.takeIf(parameterName::matches)
    return shouldLabelArgument(source, offset, name, checkSetter = true)
}

private val parameterName = Regex("""[\p{L}_][\p{L}\p{N}_]*""")
