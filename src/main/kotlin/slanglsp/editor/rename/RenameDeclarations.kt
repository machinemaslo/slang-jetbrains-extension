package slanglsp.editor.rename

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiFile
import kotlin.math.min
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.SymbolKind
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.analysis.OffsetRangeIndex
import slanglsp.analysis.sourceNameEnd
import slanglsp.editor.inspections.unused.UnusedDeclarations
import slanglsp.language.DeclarationParameters
import slanglsp.server.protocol.protocolOffset

/** Declaration-site definition requests are optional in slangd; document symbols are independent evidence. */
internal class RenameDeclarations(private val name: String) {
    // One instance per rename, used only with that operation's immutable source snapshots.
    private val indexes = mutableMapOf<PsiFile, Index>()

    fun contains(
        file: PsiFile,
        document: Document,
        stamp: Long,
        text: CharSequence,
        offset: Int,
        check: () -> Unit,
    ): Boolean {
        indexes[file]?.let { index ->
            return runReadActionBlocking {
                check()
                index.contains(offset)
            }
        }

        val future = runReadActionBlocking {
            check()
            DocumentSymbolRequests.get(file, document, stamp, batch = true)
        }
        val symbols = AnalysisDeadline.awaitOwned(future)?.nested
        return runReadActionBlocking {
            check()
            if (symbols == null) {
                false
            } else {
                val index = Index(document, text, name, symbols)
                indexes[file] = index
                index.contains(offset)
            }
        }
    }

    internal class Index(
        document: Document,
        text: CharSequence,
        name: String,
        symbols: List<DocumentSymbol>,
    ) {
        private val declarations = HashSet<Int>()
        private val ranges: OffsetRangeIndex<DeclarationRange>

        init {
            val candidates = mutableListOf<DeclarationRange>()
            val pending = ArrayDeque<DocumentSymbol?>()
            pending.addAll(symbols)
            while (pending.isNotEmpty()) {
                ProgressManager.checkCanceled()
                val symbol = pending.removeLast() ?: continue
                val selection = symbol.selectionRange?.start ?: continue
                val range = symbol.range ?: continue
                val start = document.protocolOffset(selection)
                val symbolName = symbol.name ?: continue
                // Children of a mismatched symbol are also unverified.
                val end = symbol.sourceNameEnd(text, start)
                if (end < 0) continue
                if (symbolName == name) {
                    declarations.add(start)
                }
                when (symbol.kind) {
                    SymbolKind.Function, SymbolKind.Method, SymbolKind.Struct, SymbolKind.Class, SymbolKind.Interface -> {
                        val bodyEnd = range.end?.let { min(text.length, document.protocolOffset(it)) } ?: -1
                        if (bodyEnd > end) {
                            val function = symbol.kind == SymbolKind.Function || symbol.kind == SymbolKind.Method
                            candidates.add(DeclarationRange(text, name, start, end, bodyEnd, function))
                        }
                    }
                    else -> Unit
                }
                pending.addAll(symbol.children.orEmpty())
            }
            ranges = OffsetRangeIndex(candidates.sortedBy { it.start }, DeclarationRange::start, DeclarationRange::end)
        }

        fun contains(offset: Int): Boolean {
            ProgressManager.checkCanceled()
            // Prefer later starts, as before, so enclosing declarations stay lazy when an inner one matches.
            return offset in declarations || ranges.anyAt(offset, descending = true) { it.contains(offset) }
        }
    }

    private class DeclarationRange(
        text: CharSequence,
        name: String,
        nameStart: Int,
        val start: Int,
        val end: Int,
        function: Boolean,
    ) {
        private val parameters by lazy(LazyThreadSafetyMode.NONE) {
            val named = function && DeclarationParameters.usesNamedSyntax(text, nameStart)
            DeclarationParameters.syntax(text, start, end, namedSyntax = named).parameters.asSequence()
                .filter { it.name == name }
                .mapTo(hashSetOf()) { it.range.startOffset }
        }
        private val locals by lazy(LazyThreadSafetyMode.NONE) {
            if (function) {
                UnusedDeclarations.locals(text, start, end).asSequence()
                    .filter { it.name == name }
                    .mapTo(hashSetOf()) { it.range.startOffset }
            } else {
                emptySet()
            }
        }

        fun contains(offset: Int): Boolean = offset in parameters || offset in locals
    }
}
