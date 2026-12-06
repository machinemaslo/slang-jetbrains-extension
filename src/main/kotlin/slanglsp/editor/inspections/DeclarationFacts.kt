package slanglsp.editor.inspections

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import java.lang.ref.WeakReference
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.SymbolKind
import slanglsp.analysis.DocumentSymbolReply
import slanglsp.editor.inspections.unused.UnusedDeclarations
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator.Input
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator.StaleInput
import slanglsp.server.protocol.protocolOffset

/** Source facts for one document-symbol response, shared by Naming and Unused Symbols. */
internal object DeclarationFacts {
    class Symbol(
        val name: String,
        val kind: SymbolKind,
        val range: TextRange,
        val bodyEnd: Int,
        val external: Boolean,
        val staticConstant: Boolean,
        val implementsInterface: Boolean,
        val function: UnusedDeclarations.Function?,
        val children: List<Symbol>,
    )

    /**
     * The reply can keep small facts alive. Over budget, callers that still hold the tree
     * share its existing lazy function facts, and the reply can find it while it is in use.
     */
    class Memo(private val budget: Long?) {
        private var remaining = budget ?: 0L
        private var shared: WeakReference<List<Symbol>>? = null

        @Volatile
        var retained: List<Symbol>? = null
            private set

        fun get(): List<Symbol>? = retained ?: shared?.get()

        fun remember(symbols: List<Symbol>) {
            if (budget != null) {
                shared = WeakReference(symbols)
                val bytes = estimatedBytes(symbols)
                if (bytes > remaining) {
                    return
                }
                remaining -= bytes
            }
            retained = symbols
        }

        fun account(bytes: () -> Long) {
            if (retained == null) {
                return
            }
            val additional = bytes()
            synchronized(this) {
                if (additional > remaining) {
                    retained = null
                    remaining = 0
                } else {
                    remaining -= additional
                }
            }
        }

        private fun estimatedBytes(symbols: List<Symbol>): Long {
            var bytes = 64L
            for (symbol in symbols) {
                ProgressManager.checkCanceled()
                // Include the symbol, range, name, optional function, and child list.
                bytes += 256L + 2L * symbol.name.length + estimatedBytes(symbol.children)
                if (bytes > remaining) {
                    break
                }
            }
            return bytes
        }
    }

    private val FACTS = Key.create<Memo>("slang.declarationFacts")

    fun get(input: Input, reply: DocumentSymbolReply): List<Symbol> = runReadActionBlocking {
        ProgressManager.checkCanceled()
        if (!input.source.declarationsCurrent()) throw StaleInput()
        synchronized(reply) {
            reply.getUserData(FACTS)?.get() ?: run {
                val budget = reply.declarationFactsBudget
                val memo = Memo(budget)
                val bounded = memo.takeIf { budget != null }
                val prefixes = input.prefixes()
                reply.nested.mapNotNull { collect(input, it, prefixes, bounded) }.also {
                    memo.remember(it)
                    reply.putUserData(FACTS, memo)
                }
            }
        }
    }

    fun collect(input: Input, symbol: DocumentSymbol, prefixes: DeclarationPrefixes = input.prefixes()): Symbol? =
        collect(input, symbol, prefixes, null)

    private fun collect(input: Input, symbol: DocumentSymbol, prefixes: DeclarationPrefixes, memo: Memo?): Symbol? {
        ProgressManager.checkCanceled()
        val position = symbol.selectionRange?.start ?: return null
        val endPosition = symbol.range?.end ?: return null
        val kind = symbol.kind ?: return null
        val text = input.text
        val start = input.document.protocolOffset(position)
        val name = symbol.name
        // Some slangd versions extend the selection past the identifier.
        if (start < 0 || !text.startsWith(name, start)) {
            return null
        }
        val end = start + name.length
        val prefix = prefixes.at(start)
        val bodyEnd = input.document.protocolOffset(endPosition).coerceAtMost(text.length)
        val body = if (kind == SymbolKind.Struct || kind == SymbolKind.Class) text.indexOf('{', end) else -1
        val function = if (kind == SymbolKind.Function || kind == SymbolKind.Method) {
            var beforeName = start
            while (beforeName > prefix.start && text[beforeName - 1].isWhitespace()) beforeName--
            val namedSyntax = beforeName - 4 >= prefix.start && text.startsWith("func", beforeName - 4)
            UnusedDeclarations.Function(end, bodyEnd, namedSyntax, memo)
        } else {
            null
        }
        return Symbol(
            name, kind, TextRange(start, end), bodyEnd,
            prefix.isExternal(name), prefix.staticConstant,
            (end until body).any { text[it] == ':' }, function,
            symbol.children.orEmpty().mapNotNull { collect(input, it, prefixes, memo) },
        )
    }
}
