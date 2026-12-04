package slanglsp.editor.navigation

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.platform.lsp.api.customization.LspSymbolKindCustomizer
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import javax.swing.Icon
import kotlin.time.Duration.Companion.milliseconds
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.language.NodeIcons
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.filePresentation
import slanglsp.server.nativeclient.NativeNavigationRequests

/** Classify the searched symbol once, even when its usages are in unopened files. */
internal class UsageSymbolIcon private constructor(
    private val known: Icon?,
    private val semanticToken: CompletableFuture<String?>? = null,
) : AutoCloseable {
    fun resolve(): Icon? {
        val request = semanticToken ?: return known
        val token = try {
            AnalysisDeadline.open(150.milliseconds).use { AnalysisDeadline.await(request.exceptionally { null }) }
        } catch (_: CompletionException) {
            null // The search can proceed if the icon request times out.
        }
        return when (token) {
            "type" -> AllIcons.Nodes.Type
            "class" -> AllIcons.Nodes.Class
            "struct" -> NodeIcons.struct
            "interface" -> AllIcons.Nodes.Interface
            "enum" -> AllIcons.Nodes.Enum
            "enumMember" -> AllIcons.Nodes.Constant
            "typeParameter", "parameter" -> AllIcons.Nodes.Parameter
            "variable" -> AllIcons.Nodes.Variable
            "property" -> AllIcons.Nodes.Field
            "function" -> AllIcons.Nodes.Function
            "method" -> AllIcons.Nodes.Method
            "namespace" -> AllIcons.Nodes.Package
            "macro" -> AllIcons.Nodes.Template
            else -> null
        }
    }

    override fun close() {
        semanticToken?.cancel(true)
    }

    companion object {
        private val platformSymbols = LspSymbolKindCustomizer()

        fun start(element: PsiElement): UsageSymbolIcon = runReadActionBlocking {
            val file = element.containingFile ?: return@runReadActionBlocking UsageSymbolIcon(null)
            val leaf = file.findElementAt(element.textOffset) ?: return@runReadActionBlocking UsageSymbolIcon(null)
            val previous = leaf.adjacentCodeToken(false)
            val declarationIcon = when (previous?.text) {
                "struct" -> NodeIcons.struct
                "class" -> AllIcons.Nodes.Class
                "interface" -> AllIcons.Nodes.Interface
                "enum" -> AllIcons.Nodes.Enum
                "namespace" -> AllIcons.Nodes.Package
                "typealias", "typedef" -> AllIcons.Nodes.Alias
                "module", "implementing" -> AllIcons.Nodes.Module
                else -> if (previous?.node?.elementType === SlangLexer.DIRECTIVE &&
                    previous.text.drop(1).trim() == "define") AllIcons.Nodes.Template else null
            }
            if (declarationIcon != null) return@runReadActionBlocking UsageSymbolIcon(declarationIcon)

            val offset = leaf.textOffset
            if (filePresentation(file).entryPoints.any { it.offset == offset }) {
                return@runReadActionBlocking UsageSymbolIcon(NodeIcons.entryPoint)
            }

            val virtual = file.virtualFile ?: return@runReadActionBlocking UsageSymbolIcon(null)
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file)
                ?: return@runReadActionBlocking UsageSymbolIcon(null)
            val position = getLsp4jPosition(document, offset)
            val kind = DocumentSymbolRequests.cached(file, document)?.let { kindAt(it, position) }
            if (kind != null) {
                val icon = if (kind == SymbolKind.Struct) NodeIcons.struct else platformSymbols.getIcon(kind)
                return@runReadActionBlocking UsageSymbolIcon(icon)
            }
            val requests = file.project.service<NativeNavigationRequests>()
            UsageSymbolIcon(null, requests.semanticToken(virtual, document, offset))
        }

        private fun kindAt(symbols: List<DocumentSymbol>, position: Position): SymbolKind? {
            for (symbol in symbols) {
                if (symbol.selectionRange?.start == position) return symbol.kind
                val child = symbol.children?.let { kindAt(it, position) }
                if (child != null) return child
            }
            return null
        }
    }
}
