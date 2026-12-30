package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.hints.codeVision.ModificationStampUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.SymbolKind
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.analysis.sourceNameEnd
import slanglsp.language.directiveAwareTokens
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.server.protocol.DocumentUris
import slanglsp.server.protocol.protocolOffset

private val containers = setOf(SymbolKind.Struct, SymbolKind.Class, SymbolKind.Interface, SymbolKind.Enum)
private val declarations = containers + setOf(
    SymbolKind.Field, SymbolKind.Property, SymbolKind.Function, SymbolKind.Method, SymbolKind.Constant, SymbolKind.Variable,
)

internal const val USAGE_SEARCH_LIMIT = 10

/** A daemon restart alone skips Code Vision when asynchronous results arrive without a PSI edit. */
internal fun refreshCodeVision(file: PsiFile, document: Document, reason: Any) {
    for (editor in EditorFactory.getInstance().getEditors(document, file.project)) {
        ModificationStampUtil.clearModificationStamp(editor)
    }
    DaemonCodeAnalyzer.getInstance(file.project).restart(file, reason)
}

/** Never wait for slangd inside the Code Vision read action. Each PSI revision owns its results. */
@Service(Service.Level.PROJECT)
internal class DeclarationCounts(private val project: Project, private val scope: CoroutineScope) {
    private class Revision {
        val started = AtomicBoolean()
        @Volatile
        var counts = emptyMap<Int, Int>()
    }

    private fun revision(file: PsiFile) = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(Revision(), file, PsiModificationTracker.MODIFICATION_COUNT)
    }

    fun resolved(file: PsiFile, document: Document): Map<Int, Int>? {
        val client = runningSlangClient(project) ?: return null
        val supported = client.initializeResult?.capabilities?.referencesProvider
        val references = supported != null && (supported.isRight || supported.left == true)
        val revision = revision(file)
        if (revision.started.compareAndSet(false, true)) {
            val stamp = document.modificationStamp
            val virtual = file.virtualFile
            fun current() = file.isValid && document.modificationStamp == stamp && revision(file) === revision &&
                runningSlangClient(project) === client
            scope.launch {
                delay(350.milliseconds)
                if (!readAction { current() }) return@launch
                val symbols = withTimeoutOrNull(5.seconds) {
                    DocumentSymbolRequests.get(file, document, stamp, batch = false).await()
                } ?: return@launch
                val offsets = readAction {
                    if (!current() || !symbols.allHierarchical) return@readAction emptyMap()
                    val text = document.immutableCharSequence
                    buildMap {
                        val queue = ArrayDeque(symbols.nested)
                        while (queue.isNotEmpty()) {
                            val symbol = queue.removeFirst()
                            // Walking into functions would include parameters and local variables.
                            if (symbol.kind in containers || symbol.kind == SymbolKind.Namespace || symbol.kind == SymbolKind.Module) {
                                queue.addAll(symbol.children.orEmpty())
                            }
                            if (symbol.kind !in declarations) continue
                            val start = symbol.selectionRange?.start?.let(document::protocolOffset) ?: continue
                            if (symbol.sourceNameEnd(text, start) >= 0) put(start, symbol.name)
                        }
                    }
                }
                val results = mutableMapOf<Int, Int>()
                val requests = project.service<NativeNavigationRequests>()
                withTimeoutOrNull(5.seconds) {
                    if (!references) {
                        // Older servers resolve definitions only. Never count a name match as a reference.
                        val names = offsets.values.toSet()
                        val sites = directiveAwareTokens(document.immutableCharSequence)
                            .filter { it.text in names && it.start !in offsets }
                            .groupBy { it.text }
                        for ((name, candidates) in sites) {
                            val counts = mutableMapOf<Int, Int>()
                            for ((index, candidate) in candidates.withIndex()) {
                                if (!readAction { current() }) return@withTimeoutOrNull
                                val locations = requests.definitions(virtual, document, candidate.start, verify = false).await()
                                val target = locations?.singleOrNull() ?: continue
                                val start = readAction {
                                    if (!current() || DocumentUris.findLocalFile(target.uri) != virtual) null
                                    else document.protocolOffset(target.range.start)
                                } ?: continue
                                if (offsets[start] != name) continue
                                val count = counts.getOrDefault(start, 0) + 1
                                counts[start] = count
                                // Stop expensive definition lookups only when no overload can lose its count.
                                if (count == USAGE_SEARCH_LIMIT && index < candidates.lastIndex &&
                                    offsets.values.count { it == name } == 1
                                ) {
                                    counts[start] = Int.MAX_VALUE
                                    break
                                }
                            }
                            results.putAll(counts)
                        }
                        return@withTimeoutOrNull
                    }
                    for (offset in offsets.keys) {
                        if (!readAction { current() }) break
                        val refs = requests.references(virtual, document, offset).await() ?: continue
                        results[offset] = refs.distinct().size
                    }
                }
                if (results.isEmpty()) return@launch
                withContext(Dispatchers.EDT) {
                    if (project.isDisposed || !current()) return@withContext
                    revision.counts = results
                    refreshCodeVision(file, document, this@DeclarationCounts)
                }
            }
        }
        return revision.counts
    }
}
