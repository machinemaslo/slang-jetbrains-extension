package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NlsSafe
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.*
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor
import java.util.concurrent.CompletableFuture
import kotlin.math.max
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.SymbolKind
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.analysis.ProjectSourceRevision
import slanglsp.analysis.projectSourceRevision
import slanglsp.analysis.sourceNameEnd
import slanglsp.editor.navigation.CompilerBindingProbe.Site
import slanglsp.language.SlangLanguage
import slanglsp.server.BuiltinFiles.BuiltinFile
import slanglsp.server.ServerSettings
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.server.protocol.DocumentUris.findLocalFile
import slanglsp.server.protocol.DocumentUris.fileUri
import slanglsp.server.protocol.protocolOffset

/** Indexed candidates verified with bounded requests. Callers may hold an outer read lock. */
internal object UsageSearch {
    fun process(element: PsiElement?, scope: SearchScope, consumer: Processor<in UsageInfo?>): Boolean =
        process(element, scope, null, consumer)

    fun process(
        element: PsiElement?,
        scope: SearchScope,
        verified: VerifiedDefinitions?,
        consumer: Processor<in UsageInfo?>,
    ): Boolean {
        val source = snapshot(element) ?: return true

        val project = source.file.project
        val declarations = hashSetOf<SymbolLocation>()
        val virtualFile = source.file.virtualFile

        if (virtualFile is BuiltinFile) {
            declarations.add(runReadActionBlocking { SymbolLocation.at(virtualFile.uri(), source.document, source.offset) })
        } else {
            val references = references(source)
            source.checkUnchanged()

            // A missing response falls back to indexed candidates. Empty is a valid result.
            if (references != null) {
                return processReferences(project, references, scope, consumer)
            }

            val known = verified?.takeIf {
                it.file === source.file && it.document === source.document &&
                    it.stamp == source.stamp && it.offset == source.offset &&
                    runReadActionBlocking {
                        it.revision == projectSourceRevision(project) &&
                            it.serverGeneration == ServerSettings.semanticGeneration(project)
                    }
            }
            val locations = known?.locations ?: definitions(source.file, source.document, source.offset, verify = true)
            for (location in locations) {
                declarations.add(SymbolLocation.from(location))
            }
        }

        // slangd returns null for some declaration-site definition requests (including globals).
        // In that case use the source location; candidates still require semantic confirmation.
        if (declarations.isEmpty()) {
            val binding = CompilerBindingProbe.resolveUse(
                project, Site(virtualFile, source.offset), source.document.immutableCharSequence, source.name,
            )
            declarations.add(runReadActionBlocking {
                source.checkUnchanged()
                val document = binding?.let { FileDocumentManager.getInstance().getDocument(it.file) }
                if (binding != null && document != null) {
                    SymbolLocation.at(fileUri(binding.file), document, binding.offset)
                } else {
                    SymbolLocation.at(fileUri(virtualFile), source.document, source.offset)
                }
            })
        }

        source.checkUnchanged()

        return processCandidates(source, declarations, scope, consumer)
    }

    /** Absence must be proven: unresolved candidates are not evidence of an unused symbol. */
    @JvmStatic
    fun isUnused(element: PsiElement?): Boolean {
        return isUnused(element, null)
    }

    fun isUnused(
        element: PsiElement?,
        timing: AnalysisTiming?,
        batch: Boolean = false,
    ): Boolean {
        val source = snapshot(element) ?: return false
        return source.offset in unusedOffsets(
            source.file, source.document, listOf(source.offset), timing, batch, check = source::checkUnchanged,
        )
    }

    fun unusedOffsets(
        file: PsiFile,
        document: Document,
        offsets: List<Int>,
        timing: AnalysisTiming?,
        batch: Boolean,
        sourceOccurrences: Map<String, List<Int>>? = null,
        onVerification: (VirtualFile, CharSequence) -> Unit = { _, _ -> },
        check: () -> Unit = {},
    ): Set<Int> {
        val project = file.project
        if (offsets.isEmpty() || !batch && runningSlangClient(project) == null) {
            return emptySet()
        }
        val sourceFile = file.virtualFile ?: return emptySet()
        val candidates = project.service<ProjectUsageCandidates>()
        val (revision, bufferSnapshot, pending) = runReadActionBlocking {
            check()
            val revision = candidates.revision()
            val uri = fileUri(sourceFile)
            val groups = mutableMapOf<String, Declarations>()
            for (offset in offsets) {
                ProgressManager.checkCanceled()
                val leaf = file.findElementAt(offset) ?: continue
                if (leaf.textOffset != offset || !isSlangIdentifier(leaf)) continue
                val name = leaf.text
                if (sourceOccurrences != null && (sourceOccurrences[name]?.binarySearch(offset) ?: -1) < 0) {
                    // The declaration must agree with the lexical snapshot used for its search.
                    continue
                }
                val group = groups.getOrPut(name, ::Declarations)
                val location = SymbolLocation.at(uri, document, offset)
                group.locations[offset] = location
                group.unused[location] = offset
            }
            Triple(revision, document.modificationStamp to document.immutableCharSequence, groups)
        }
        val (stamp, text) = bufferSnapshot
        val definitions = DefinitionLocations(deduplicateWireLocations = true)

        fun checkSource() {
            if (!file.isValid || document.modificationStamp != stamp) {
                throw ProcessCanceledException()
            }
        }

        fun verify(
            candidate: PsiFile,
            buffer: Document,
            bufferStamp: Long,
            occurrences: Map<String, List<Int>>,
            content: CharSequence,
        ) {
            val inSource = candidate === file
            val windows = unusedReferenceWindows(occurrences, pending.keys) { name ->
                if (inSource) pending.getValue(name).locations.keys.singleOrNull() else null
            }.iterator()
            if (!windows.hasNext()) return

            onVerification(candidate.virtualFile, content)
            val fields by lazy(LazyThreadSafetyMode.NONE) {
                fieldDeclarations(candidate, buffer, bufferStamp, content)
            }
            for (window in windows) {
                val names = window.map { it.second }
                val started = if (timing != null) System.nanoTime() else 0L
                val completed = try {
                    processVerifiedWindow(
                        candidate, buffer, window.map { it.first },
                        check = {
                            checkSource()
                            if (!candidate.isValid || buffer.modificationStamp != bufferStamp) {
                                throw ProcessCanceledException()
                            }
                        },
                        definitions = definitions,
                        names = names,
                        shouldProcess = { index -> names[index] in pending },
                        reuseSuccessfulReplies = batch,
                    ) { index, offset, targets ->
                        val name = names[index]
                        val declarations = pending.getValue(name)
                        val ownDeclaration = if (inSource) declarations.locations[offset] else null
                        if (targets.isEmpty()) {
                            // A declaration is not a use of another struct's same-named field.
                            if (offset !in fields) {
                                declarations.unused.keys.removeIf { it != ownDeclaration }
                            }
                        } else {
                            for (target in targets) {
                                val location = SymbolLocation.from(target)
                                if (location != ownDeclaration) {
                                    declarations.unused.remove(location)
                                }
                            }
                        }
                        if (declarations.unused.isEmpty()) pending.remove(name)
                        pending.isNotEmpty()
                    }
                } finally {
                    timing?.referenceBatchCompleted(System.nanoTime() - started)
                }
                if (!completed) return
            }
        }

        fun verifyFile(origin: VirtualFile): Boolean {
            ProgressManager.checkCanceled()
            val snapshot = runReadActionBlocking {
                checkSource()
                val buffer = FileDocumentManager.getInstance().getDocument(origin) ?: return@runReadActionBlocking null
                Triple(buffer, buffer.modificationStamp, buffer.immutableCharSequence)
            } ?: return false

            val (buffer, bufferStamp, content) = snapshot
            val occurrences = candidates.occurrences.index(origin, buffer, bufferStamp, content, pending.keys)
            if (occurrences.isNotEmpty()) {
                val psi = runReadActionBlocking { PsiManager.getInstance(project).findFile(origin) } ?: return false
                verify(psi, buffer, bufferStamp, occurrences, content)
            }
            return true
        }

        // Verify the declaration file first. Candidate search checks unsaved buffers before disk postings.
        verify(file, document, stamp, sourceOccurrences ?: UsageCandidates.index(text, pending.keys), text)
        if (pending.isNotEmpty() &&
            !IndexedSourceFiles.processWordCandidates(project, pending.keys, sourceFile, candidates.postings, ::verifyFile)) {
            return emptySet()
        }

        runReadActionBlocking {
            check()
            checkSource()
            if (candidates.revision() != revision) {
                throw ProcessCanceledException()
            }
        }
        return pending.values.flatMapTo(mutableSetOf()) { it.unused.values }
    }

    private fun fieldDeclarations(file: PsiFile, document: Document, stamp: Long, text: CharSequence): Set<Int> {
        val symbols = DocumentSymbolRequests.await(file, document, stamp, batch = true) ?: return emptySet()
        return runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp) throw ProcessCanceledException()
            buildSet {
                val remaining = ArrayDeque(symbols.nested)
                while (remaining.isNotEmpty()) {
                    ProgressManager.checkCanceled()
                    val symbol = remaining.removeLast()
                    val start = symbol.selectionRange?.start?.let(document::protocolOffset) ?: continue
                    if (symbol.sourceNameEnd(text, start) < 0) continue
                    if (symbol.kind == SymbolKind.Field) add(start)
                    remaining.addAll(symbol.children.orEmpty())
                }
            }
        }
    }

    /** Round-robin sites within one file, dropping names resolved in earlier windows. */
    internal fun unusedReferenceWindows(
        occurrences: Map<String, List<Int>>,
        pendingNames: Set<String>,
        ownOffset: (String) -> Int?,
    ): Sequence<List<Pair<Int, String>>> = sequence {
        val remaining = ArrayDeque<Pair<String, Iterator<Int>>>()
        for ((name, offsets) in occurrences) {
            ProgressManager.checkCanceled()
            if (name !in pendingNames) {
                continue
            }

            val declarationOffset = ownOffset(name)
            val sites = offsets.asSequence().filter { it != declarationOffset }.iterator()
            if (sites.hasNext()) {
                remaining.addLast(name to sites)
            }
        }

        while (remaining.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val next = remaining.removeFirst()
            val (name, sites) = next
            if (name !in pendingNames) {
                continue
            }

            val offset = sites.next()
            if (sites.hasNext()) {
                remaining.addLast(next)
            }
            yield(offset to name)
        }
    }.chunked(DEFINITION_WINDOW)

    private class Declarations {
        val locations = mutableMapOf<Int, SymbolLocation>()
        val unused = mutableMapOf<SymbolLocation, Int>()
    }

    private fun snapshot(element: PsiElement?): Source? {
        if (element == null) {
            return null
        }
        return runReadActionBlocking {
            if (!element.isValid) {
                return@runReadActionBlocking null
            }
            val file = element.containingFile ?: return@runReadActionBlocking null
            val virtualFile = file.virtualFile ?: return@runReadActionBlocking null
            if (!virtualFile.isInLocalFileSystem && virtualFile !is BuiltinFile) {
                return@runReadActionBlocking null
            }
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return@runReadActionBlocking null
            val leaf = file.findElementAt(element.textOffset) ?: return@runReadActionBlocking null
            val name = leaf.text ?: return@runReadActionBlocking null
            Source(file, document, document.modificationStamp, leaf.textOffset, name)
        }
    }

    private fun processReferences(
        project: Project,
        references: List<Location>,
        scope: SearchScope,
        consumer: Processor<in UsageInfo?>
    ): Boolean {
        // Location equality compares the URI and both ends of the range.
        val seen = HashSet<Location>()

        for (reference in references) {
            ProgressManager.checkCanceled()
            if (!seen.add(reference)) {
                continue
            }
            val target = NavigationTargets.toPsiElement(reference, project) ?: continue
            val usage = runReadActionBlocking {
                if (PsiSearchScopeUtil.isInScope(scope, target)) {
                    UsageInfo(target)
                } else {
                    null
                }
            }

            if (usage != null && !consumer.process(usage)) {
                return false
            }
        }

        return true
    }

    private fun processCandidates(
        source: Source,
        declarations: Set<SymbolLocation>,
        scope: SearchScope,
        consumer: Processor<in UsageInfo?>
    ): Boolean {
        val project = source.file.project
        val files = IndexedSourceFiles.withWord(project, scope, source.name)
        val declarationsByFile = declarations.groupBy(SymbolLocation::uri)
        val definitions = DefinitionLocations(deduplicateWireLocations = true)
        val unresolved = linkedMapOf<Site, Source>()
        var visited = 0

        for (file in files) {
            source.checkUnchanged()
            val indicator = ProgressManager.getInstance().progressIndicator

            if (indicator != null) {
                indicator.text = SlangBundle.message("usages.progress", source.name)
                indicator.text2 = file.name
                indicator.fraction = (visited++).toDouble() / max(1, files.size)
            }

            val (document, stamp, text) = runReadActionBlocking {
                val document = FileDocumentManager.getInstance().getDocument(file) ?: return@runReadActionBlocking null
                Triple(document, document.modificationStamp, document.immutableCharSequence)
            } ?: continue
            val offsets = UsageCandidates.find(text, source.name)
            val (candidate, inScopeOffsets, knownName) = runReadActionBlocking {
                source.checkUnchanged()
                if (!file.isValid || document.modificationStamp != stamp) throw ProcessCanceledException()
                if (offsets.isEmpty()) return@runReadActionBlocking null

                val psi = PsiManager.getInstance(project).findFile(file) ?: return@runReadActionBlocking null
                if (!psi.isValid) throw ProcessCanceledException()

                val candidate = Source(psi, document, stamp, 0, source.name)
                // Committed Slang PSI and the snapshot lexer describe the same tokens.
                // Global scopes only need the containing file and its context.
                val fileScoped = scope is GlobalSearchScope && candidate.file.language === SlangLanguage.INSTANCE &&
                    PsiDocumentManager.getInstance(project).isCommitted(document)
                if (fileScoped && !PsiSearchScopeUtil.isInScope(scope, candidate.file)) {
                    return@runReadActionBlocking null
                }

                val declarationOffsets = declarationsByFile[fileUri(file)]
                    ?.mapNotNullTo(hashSetOf()) { declarationOffset(document, it) }.orEmpty()
                val inScope = offsets.filter { offset ->
                    ProgressManager.checkCanceled()
                    if (offset in declarationOffsets) return@filter false
                    if (fileScoped) return@filter true

                    val leaf = candidate.file.findElementAt(offset)
                    leaf != null && PsiSearchScopeUtil.isInScope(scope, leaf)
                }
                Triple(candidate, inScope, source.name.takeIf { fileScoped })
            } ?: continue

            val completed =
                processDefinitions(
                    candidate.file,
                    candidate.document,
                    inScopeOffsets,
                    verify = true,
                    definitions = definitions,
                    knownName = knownName,
                    check = {
                        source.checkUnchanged()
                        candidate.checkUnchanged()
                    }) { offset, targets ->
                        if (targets.isEmpty()) unresolved[Site(file, offset)] = candidate
                        if (targets.none { SymbolLocation.from(it) in declarations }) {
                            return@processDefinitions true
                        }
                        val usage = runReadActionBlocking {
                            UsageInfo(candidate.file, offset, offset + source.name.length)
                        }
                        consumer.process(usage)
                    }

            if (!completed) {
                return false
            }
        }

        if (unresolved.isNotEmpty()) {
            val declarationSites = runReadActionBlocking {
                declarations.mapNotNull { declaration ->
                    val file = findLocalFile(declaration.uri.toString()) ?: return@mapNotNull null
                    val document = FileDocumentManager.getInstance().getDocument(file) ?: return@mapNotNull null
                    declarationOffset(document, declaration)?.let { Site(file, it) }
                }
            }
            if (declarationSites.isEmpty()) return true

            val probe = CompilerBindingProbe.capture(project) ?: return true
            val marks = probe.declarationStarts(declarationSites)
            val replies = probe.bindings(source.name, marks, unresolved.keys.mapTo(linkedSetOf(), Site::file)) ?: return true
            for ((site, candidate) in unresolved) {
                ProgressManager.checkCanceled()
                if (replies[site]?.singleOrNull() !in marks.keys) continue

                val usage = runReadActionBlocking {
                    source.checkUnchanged()
                    candidate.checkUnchanged()
                    UsageInfo(candidate.file, site.offset, site.offset + source.name.length)
                }
                if (!consumer.process(usage)) return false
            }
        }
        return true
    }

    private fun declarationOffset(document: Document, declaration: SymbolLocation): Int? {
        val line = declaration.line
        if (line !in 0..<document.lineCount) return null

        val start = document.getLineStartOffset(line)
        val width = document.getLineEndOffset(line) - start
        return declaration.character.takeIf { it in 0..width }?.let { start + it }
    }

    private fun references(source: Source): List<Location>? {
        val file = source.file.virtualFile ?: return null
        val future = source.file.project.service<NativeNavigationRequests>()
            .references(file, source.document, source.offset)
        return AnalysisDeadline.awaitOwned(future)
    }

    private fun requestDefinition(file: PsiFile, document: Document, offset: Int, verify: Boolean): DefinitionRequest {
        val name = runReadActionBlocking { identifierName(file, offset) }

        val future = file.virtualFile?.let {
            file.project.service<NativeNavigationRequests>().definitions(it, document, offset, verify)
        }
        return DefinitionRequest(future, file, offset, name, verify)
    }

    @JvmStatic
    fun definitions(file: PsiFile, document: Document, offset: Int, verify: Boolean = false): List<Location> {
        requestDefinition(file, document, offset, verify).use { request ->
            return request.await(DefinitionLocations()).orEmpty()
        }
    }

    class VerifiedDefinitions(
        val file: PsiFile,
        val document: Document,
        val stamp: Long,
        val offset: Int,
        val revision: ProjectSourceRevision,
        val serverGeneration: Long,
        val locations: List<Location>,
    )

    fun verifiedDefinitions(file: PsiFile, document: Document, stamp: Long, offset: Int): VerifiedDefinitions? {
        val project = file.project
        val (revision, serverGeneration) = runReadActionBlocking {
            if (!file.isValid || document.modificationStamp != stamp) return@runReadActionBlocking null

            projectSourceRevision(project) to ServerSettings.semanticGeneration(project)
        } ?: return null
        val locations = requestDefinition(file, document, offset, verify = true).use { it.await(DefinitionLocations()) }
            ?: return null
        return VerifiedDefinitions(file, document, stamp, offset, revision, serverGeneration, locations)
    }

    // Keep a small window in flight, preserving result order and cancelling unused requests.
    fun processDefinitions(
        file: PsiFile,
        document: Document,
        offsets: List<Int>,
        verify: Boolean = false,
        check: () -> Unit,
        definitions: DefinitionLocations = DefinitionLocations(),
        knownName: String? = null,
        consumer: (offset: Int, targets: List<Location>) -> Boolean
    ): Boolean {
        for (start in offsets.indices step DEFINITION_WINDOW) {
            val window = offsets.subList(start, minOf(start + DEFINITION_WINDOW, offsets.size))
            if (verify) {
                val names = knownName?.let { name -> List(window.size) { name } }
                val completed = processVerifiedWindow(file, document, window, check, definitions, names) { _, offset, targets ->
                    consumer(offset, targets)
                }
                if (!completed) {
                    return false
                }
                continue
            }
            val requests = mutableListOf<DefinitionRequest>()
            try {
                for (offset in window) {
                    ProgressManager.checkCanceled()
                    runReadActionBlocking(check)
                    requests.add(requestDefinition(file, document, offset, verify = false))
                }

                for (request in requests) {
                    val targets = request.await(definitions).orEmpty()
                    runReadActionBlocking(check)

                    if (!consumer(request.offset, targets)) {
                        return false
                    }
                }
            } finally {
                requests.forEach { it.close() }
            }
        }

        return true
    }

    private fun processVerifiedWindow(
        file: PsiFile,
        document: Document,
        offsets: List<Int>,
        check: () -> Unit,
        definitions: DefinitionLocations,
        names: List<String?>? = null,
        shouldProcess: (index: Int) -> Boolean = { true },
        reuseSuccessfulReplies: Boolean = false,
        consumer: (index: Int, offset: Int, targets: List<Location>) -> Boolean,
    ): Boolean {
        ProgressManager.checkCanceled()
        val (stamp, identifiers) = runReadActionBlocking {
            check()
            document.modificationStamp to (names ?: offsets.map { identifierName(file, it) })
        }
        val batch = file.virtualFile?.let {
            file.project.service<NativeNavigationRequests>()
                .verificationDefinitions(it, document, stamp, offsets, reuseSuccessfulReplies)
        }
        batch.use {
            for ((index, offset) in offsets.withIndex()) {
                if (!shouldProcess(index)) {
                    ProgressManager.checkCanceled()
                    continue
                }

                val response = batch?.replies?.get(index)?.let { AnalysisDeadline.await(it) }.orEmpty()
                val targets = definitions.normalize(file, offset, identifiers[index], response, verify = true)
                runReadActionBlocking(check)
                if (!consumer(index, offset, targets)) {
                    return false
                }
            }
        }
        return true
    }

    private fun identifierName(file: PsiFile, offset: Int): @NlsSafe String? =
        file.findElementAt(offset)?.takeIf(::isSlangIdentifier)?.text

    internal const val DEFINITION_WINDOW = 8

    @JvmRecord
    private data class Source(
        val file: PsiFile,
        val document: Document,
        val stamp: Long,
        val offset: Int,
        val name: String
    ) {
        fun checkUnchanged() {
            ProgressManager.checkCanceled()

            if (document.modificationStamp != stamp) {
                throw ProcessCanceledException()
            }
        }
    }

    @JvmRecord
    private data class DefinitionRequest(
        val future: CompletableFuture<List<Location>?>?,
        val file: PsiFile,
        val offset: Int,
        val name: String?,
        val verify: Boolean = false,
    ) : AutoCloseable {
        override fun close() {
            if (future != null && !future.isDone) {
                future.cancel(true)
            }
        }

        fun await(definitions: DefinitionLocations): List<Location>? {
            val pending = future ?: return null
            val result = AnalysisDeadline.await(pending) ?: return null

            return definitions.normalize(file, offset, name, result, verify)
        }
    }
}
