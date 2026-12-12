package slanglsp.editor.rename

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleManager.Companion.getInstance
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NlsSafe
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.usageView.UsageInfo
import com.intellij.usageView.UsageViewUtil
import java.net.URI
import org.jetbrains.annotations.PropertyKey
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.ProjectSourceRevision
import slanglsp.analysis.projectSourceRevision
import slanglsp.editor.inspections.BatchInspectionResults
import slanglsp.editor.inspections.naming.InconsistentNamingInspection
import slanglsp.editor.navigation.CompilerBindingProbe
import slanglsp.editor.navigation.CompilerBindingProbe.Site
import slanglsp.editor.navigation.DefinitionLocations
import slanglsp.editor.navigation.IndexedSourceFiles
import slanglsp.editor.navigation.ProjectUsageCandidates
import slanglsp.editor.navigation.SymbolLocation
import slanglsp.editor.navigation.UsageCandidates
import slanglsp.editor.navigation.UsageSearch
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens
import slanglsp.server.BuiltinFiles
import slanglsp.server.ServerSettings
import slanglsp.server.protocol.DocumentUris
import slanglsp.settings.project.ProjectSettings

/** A project-local rename verified by definitions, with an immutable document snapshot. */
internal class RenamePlan
private constructor(
    private val project: Project,
    val oldName: String,
    val newName: String,
    private val snapshot: Snapshot<Source>,
    private val semantics: SemanticRevision,
    edits: List<Edit>
) {
    private class Source(
        val file: PsiFile,
        val document: Document,
        val stamp: Long,
        val uri: URI,
    ) {
        fun check() {
            check(file.isValid && file.virtualFile.isValid && document.modificationStamp == stamp &&
                uri == DocumentUris.fileUri(file.virtualFile)) {
                SlangBundle.message("rename.files.changed.during.rename.run.rename.again")
            }
        }
    }

    private class SearchSource(
        val source: Source,
        val text: CharSequence,
        file: VirtualFile,
        name: String,
        occurrences: UsageCandidates.Observations,
    ) {
        val offsets by lazy(LazyThreadSafetyMode.NONE) {
            occurrences.index(file, source.document, source.stamp, text, setOf(name))[name].orEmpty()
        }
    }

    private class OtherSource(private val file: VirtualFile, documents: FileDocumentManager) {
        private val url = file.url
        private val fileStamp = file.modificationStamp
        // Loading a saved buffer assigns the VFS stamp. Observe edited buffers without opening closed files.
        private val documentStamp = documents.getCachedDocument(file)?.modificationStamp ?: fileStamp

        fun check(documents: FileDocumentManager) {
            check(file.isValid && file.url == url && file.modificationStamp == fileStamp &&
                (documents.getCachedDocument(file)?.modificationStamp ?: fileStamp) == documentStamp) {
                SlangBundle.message("rename.files.changed.during.rename.run.rename.again")
            }
        }
    }

    private class Snapshot<T>(val files: Set<VirtualFile>, val candidates: List<T>, val others: List<OtherSource>)

    private data class Revision(val sources: ProjectSourceRevision, val indexing: Long)
    private class Validation(val revision: Revision, val usages: Array<UsageInfo>? = null)

    private class SemanticRevision(private val project: Project) {
        private val settings = ProjectSettings.getInstance(project)
        private val analysis = settings.sourceAnalysisSettings()
        private val generation = ServerSettings.semanticGeneration(project)

        fun check() {
            // A settings change and revert can happen while requests are in flight.
            check(analysis === settings.sourceAnalysisSettings() && generation == ServerSettings.semanticGeneration(project)) {
                SlangBundle.message("rename.the.symbol.changed.run.rename.again")
            }
        }
    }

    @JvmRecord private data class Edit(val source: Source, val offset: Int)

    private val local = snapshot.files.all(VirtualFile::isInLocalFileSystem)
    private val edits = edits.toList()
    @Volatile private var lastValidation: Validation? = null

    @JvmRecord
    private data class Declaration(
        val candidate: SearchSource,
        val symbol: SymbolLocation,
        val offset: Int,
        val verifiedOrigin: UsageSearch.VerifiedDefinitions?,
    )

    fun usages(): Array<UsageInfo> = runReadActionBlocking { previewUsages(validate()).copyOf() }

    fun requiresPreview(): Boolean = runReadActionBlocking {
        validate()
        if (hasUnloadedModules() || edits.any { !it.source.document.isWritable }) {
            return@runReadActionBlocking true
        }

        // All edits are code usages of the PsiFile itself. The platform checks the
        // element's writability and its file's generated status, regardless of the edit range.
        val fileUsages = edits.asSequence().distinctBy(Edit::source).map { (source, offset) ->
            UsageInfo(source.file, offset, offset + oldName.length)
        }.toList().toTypedArray()
        UsageViewUtil.reportNonRegularUsages(fileUsages, project) || UsageViewUtil.hasReadOnlyUsages(fileUsages)
    }

    private fun previewUsages(validation: Validation?): Array<UsageInfo> {
        validation?.usages?.let { return it }
        val usages = Array(edits.size) { index ->
            val (source, offset) = edits[index]
            UsageInfo(source.file, offset, offset + oldName.length)
        }
        if (validation != null) {
            lastValidation = Validation(validation.revision, usages)
        }
        return usages
    }

    /** The platform exposes unloaded-module detection only through this experimental API. */
    @Suppress("UnstableApiUsage")
    private fun hasUnloadedModules(): Boolean {
        return !getInstance(project).unloadedModuleDescriptions.isEmpty()
    }

    private fun revision(): Revision? {
        val indexing = DumbService.getInstance(project)
        if (!local || indexing.isDumb) return null

        return Revision(projectSourceRevision(project), indexing.modificationTracker.modificationCount)
    }

    private fun validate(forWrite: Boolean = false): Validation? {
        ProgressManager.checkCanceled()
        semantics.check()
        val revision = revision()
        // Query the live file set even on a cache hit: the type index may have caught up
        // since a previous preview without any further change to project sources.
        check(snapshot.files == IndexedSourceFiles.inProject(project)) {
            SlangBundle.message("rename.project.files.changed.run.rename.again")
        }
        lastValidation?.takeIf { it.revision == revision }?.let {
            if (forWrite) checkEdits(writable = true)
            semantics.check()
            return it
        }
        lastValidation = null
        val documents = FileDocumentManager.getInstance()
        for (source in snapshot.candidates) {
            ProgressManager.checkCanceled()
            source.check()
        }
        for (source in snapshot.others) {
            ProgressManager.checkCanceled()
            source.check(documents)
        }

        checkEdits(writable = forWrite)
        val validation = revision?.takeIf { it == revision() }?.let(::Validation)
        semantics.check()
        lastValidation = validation
        return validation
    }

    private fun checkEdits(writable: Boolean) {
        val texts = mutableMapOf<Source, CharSequence>()
        for ((source, offset) in edits) {
            ProgressManager.checkCanceled()
            val text = texts.getOrPut(source) {
                if (writable) {
                    source.check()
                    check(source.file.isWritable && source.document.isWritable) {
                        SlangBundle.message("rename.read.only", source.file.name)
                    }
                }
                source.document.immutableCharSequence
            }
            check(text.regionMatches(offset, oldName, 0, oldName.length)) {
                SlangBundle.message("rename.a.usage.changed.run.rename.again")
            }
        }
    }

    fun apply() {
        project.service<ReflectionRenameRegeneration>().renamed(applyAndCollectDocuments())
    }

    fun applyAndCollectDocuments(): List<Document> {
        val rows = edits.groupBy({ it.source.file }, Edit::offset).flatMap { (file, offsets) ->
            BatchInspectionResults.matching(file, InconsistentNamingInspection.ID, offsets.toSet())
        }
        WriteCommandAction.runWriteCommandAction(
            project,
            SlangBundle.message("rename.command", oldName, newName),
            null,
            {
                // A current revision covers the whole search; the actual edit sites must still be writable.
                validate(forWrite = true)
                CommandProcessor.getInstance().markCurrentCommandAsGlobal(project)
                for ((source, offset) in edits.sortedByDescending(Edit::offset)) {
                    source.document.replaceString(offset, offset + oldName.length, newName)
                }
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            })
        rows.forEach(BatchInspectionResults::resolve)
        return edits.map { it.source.document }.distinct()
    }

    companion object {
        @JvmStatic
        fun validName(name: String?): Boolean {
            return name != null &&
                name.isAsciiIdentifier() &&
                UsageCandidates.find(name, name) == listOf(0)
        }

        @JvmStatic
        fun collect(element: PsiElement?, newName: String?): RenamePlan {
            if (!validName(newName)) {
                throw invalidRename("rename.enter.a.slang.identifier.not.a.keyword.or.built.in.type")
            }

            val project = element!!.project
            val name = runReadActionBlocking<@NlsSafe String?> { element.text }

            if (!validName(name) || name == newName) {
                throw invalidRename("rename.choose.a.different.identifier")
            }

            val search = snapshotSources(project, element, name!!)
            val semantics = SemanticRevision(project)
            val edits = AnalysisDeadline.open().use {
                val declarations = RenameDeclarations(name)
                val declaration = resolveDeclaration(element, search, name)
                collectEdits(search.candidates, declaration, declarations, name, newName!!)
            }
            val snapshot = Snapshot(search.files, search.candidates.map(SearchSource::source), search.others)
            val plan = RenamePlan(project, name, newName!!, snapshot, semantics, edits)

            runReadActionBlocking { plan.validate() }

            return plan
        }

        private fun snapshotSources(project: Project, element: PsiElement, name: String): Snapshot<SearchSource> {
            return runReadActionBlocking {
                val (files, candidates) = IndexedSourceFiles.projectSearch(project, name)
                val origin = element.containingFile?.virtualFile
                val psiManager = PsiManager.getInstance(project)
                val documents = FileDocumentManager.getInstance()
                val occurrences = project.service<ProjectUsageCandidates>().occurrences
                val sources = ArrayList<SearchSource>()
                val others = ArrayList<OtherSource>()
                for (file in files) {
                    ProgressManager.checkCanceled()
                    if (file != origin && file !in candidates) {
                        others.add(OtherSource(file, documents))
                        continue
                    }
                    val psi = psiManager.findFile(file)
                    val document = documents.getDocument(file)
                    check(psi != null && document != null) {
                        SlangBundle.message("rename.cannot.read", file.name)
                    }

                    val source = Source(psi, document, document.modificationStamp, DocumentUris.fileUri(file))
                    sources.add(SearchSource(source, document.immutableCharSequence, file, name, occurrences))
                }
                Snapshot(files, sources, others)
            }
        }

        private fun resolveDeclaration(
            element: PsiElement,
            snapshot: Snapshot<SearchSource>,
            name: String,
        ): Declaration {
            val (originCandidate, originOffset) = runReadActionBlocking {
                val file = element.containingFile
                val candidate = snapshot.candidates.firstOrNull { it.source.file === file }
                    ?: throw invalidRename("rename.only.symbols.declared.in.this.project.s.slang.files.can.be.renamed")
                candidate.source.check()
                candidate to element.textOffset
            }

            val origin = originCandidate.source
            val verifiedOrigin = UsageSearch.verifiedDefinitions(origin.file, origin.document, origin.stamp, originOffset)
                ?.takeIf { it.locations.isNotEmpty() }
            runReadActionBlocking { origin.check() }
            val targets = verifiedOrigin?.locations?.mapTo(hashSetOf(), SymbolLocation::from).orEmpty()

            if (targets.size > 1) {
                return targets.map {
                    namespacePart(snapshot.candidates, it)
                        ?: throw invalidRename("rename.the.symbol.has.multiple.definitions.and.cannot.be.renamed.safely")
                }.first()
            }

            if (targets.all { BuiltinFiles.moduleName(it.uri.toString()) != null }) {
                val binding = CompilerBindingProbe.resolveUse(
                    origin.file.project, Site(origin.file.virtualFile, originOffset), originCandidate.text, name,
                )
                if (binding != null) {
                    val candidate = snapshot.candidates.firstOrNull { it.source.file.virtualFile == binding.file }
                        ?: throw invalidRename("rename.slangd.did.not.identify.a.matching.declaration")
                    return runReadActionBlocking {
                        origin.check()
                        candidate.source.check()
                        if (candidate.offsets.binarySearch(binding.offset) < 0) {
                            throw invalidRename("rename.slangd.did.not.identify.a.matching.declaration")
                        }
                        val symbol = SymbolLocation.at(candidate.source.uri, candidate.source.document, binding.offset)
                        Declaration(candidate, symbol, binding.offset, null)
                    }
                }
            }

            val symbol = targets.singleOrNull() ?: runReadActionBlocking {
                origin.check()
                SymbolLocation.at(origin.uri, origin.document, originOffset)
            }
            val candidate = snapshot.candidates.firstOrNull { it.source.uri == symbol.uri }
            if (candidate == null) {
                val inProject = runReadActionBlocking { DocumentUris.findLocalFile(symbol.uri.toString()) in snapshot.files }
                if (inProject) {
                    throw invalidRename("rename.slangd.did.not.identify.a.matching.declaration")
                }
                throw invalidRename("rename.built.in.and.external.declarations.cannot.be.renamed")
            }

            val offset = declarationOffset(candidate, symbol)

            if (offset < 0) {
                throw invalidRename("rename.slangd.did.not.identify.a.matching.declaration")
            }

            return Declaration(candidate, symbol, offset, verifiedOrigin)
        }

        private fun declarationOffset(candidate: SearchSource, symbol: SymbolLocation): Int {
            val source = candidate.source
            val offset = runReadActionBlocking {
                source.check()
                if (symbol.line < 0 || symbol.line >= source.document.lineCount) {
                    return@runReadActionBlocking null
                }
                source.document.getLineStartOffset(symbol.line) + symbol.character
            } ?: return -1
            return if (candidate.offsets.binarySearch(offset) >= 0) offset else -1
        }

        private fun namespacePart(candidates: List<SearchSource>, symbol: SymbolLocation): Declaration? {
            val candidate = candidates.singleOrNull { it.source.uri == symbol.uri } ?: return null
            val offset = declarationOffset(candidate, symbol)
            if (offset < 0) return null
            val tokens = sourceTokens(candidate.text).iterator()
            var previous = ""
            for (token in tokens) {
                if (token.start == offset) {
                    if (previous != "namespace" || !tokens.hasNext() || tokens.next().text != "{") return null
                    return Declaration(candidate, symbol, offset, null)
                }
                previous = token.text
            }
            return null
        }

        private fun collectEdits(
            candidates: List<SearchSource>,
            declaration: Declaration,
            declarations: RenameDeclarations,
            name: String,
            replacement: String,
        ): MutableList<Edit> {
            val origin = declaration.candidate
            val sites = linkedSetOf(Edit(origin.source, declaration.offset))
            val definitions = DefinitionLocations(deduplicateWireLocations = true)
            val unresolved = linkedSetOf<Site>()
            val builtinReplies = linkedSetOf<Site>()
            val references = mutableMapOf<SymbolLocation, MutableList<Edit>>()
            val linked = mutableMapOf<SymbolLocation, MutableSet<SymbolLocation>>()

            for (candidate in candidates) {
                val source = candidate.source
                val indicator = ProgressManager.getInstance().progressIndicator

                if (indicator != null) {
                    indicator.text2 = source.file.name
                }

                val declarationOffset = declaration.offset.takeIf { candidate === origin }
                val verifiedOrigin = declaration.verifiedOrigin?.takeIf {
                    it.file === source.file && it.document === source.document && it.stamp == source.stamp &&
                        it.offset != declarationOffset && candidate.offsets.binarySearch(it.offset) >= 0 &&
                        runReadActionBlocking {
                            source.check()
                            val project = source.file.project
                            it.revision == projectSourceRevision(project) &&
                                it.serverGeneration == ServerSettings.semanticGeneration(project)
                        }
                }
                if (verifiedOrigin != null) {
                    // Its single normalized target is the declaration we selected above.
                    sites.add(Edit(source, verifiedOrigin.offset))
                }

                val offsets = if (declarationOffset != null || verifiedOrigin != null) {
                    candidate.offsets.filterNot { it == declarationOffset || it == verifiedOrigin?.offset }
                } else {
                    candidate.offsets
                }

                UsageSearch.processDefinitions(
                    source.file, source.document, offsets, verify = true, check = { source.check() }, definitions = definitions,
                ) { offset, locations ->
                    val targets = locations.mapTo(mutableSetOf(), SymbolLocation::from)
                    // Inside a cast slangd can point at the conversion's builtin __init instead
                    // of the field under the cursor. Ask the compiler before discarding that site.
                    if (locations.isNotEmpty() && locations.all { BuiltinFiles.moduleName(it.uri) != null }) {
                        builtinReplies.add(Site(source.file.virtualFile, offset))
                        return@processDefinitions true
                    }
                    if (targets.isEmpty() &&
                        !declarations.contains(
                            source.file, source.document, source.stamp, candidate.text, offset, source::check,
                        )
                    ) {
                        unresolved.add(Site(source.file.virtualFile, offset))
                    }

                    val first = targets.firstOrNull() ?: return@processDefinitions true
                    references.getOrPut(first) { mutableListOf() }.add(Edit(source, offset))
                    for (target in targets) {
                        if (target == first) continue
                        linked.getOrPut(first) { mutableSetOf() }.add(target)
                        linked.getOrPut(target) { mutableSetOf() }.add(first)
                    }
                    true
                }
            }

            // Slang merges namespaces from imported modules. Only link declarations that slangd
            // returned together for a use, never unrelated namespaces with the same spelling.
            val pending = ArrayDeque<SymbolLocation>()
            val seen = hashSetOf<SymbolLocation>()
            pending.add(declaration.symbol)
            while (pending.isNotEmpty()) {
                ProgressManager.checkCanceled()
                val symbol = pending.removeFirst()
                if (!seen.add(symbol)) continue
                if (symbol in linked) {
                    val part = namespacePart(candidates, symbol)
                        ?: throw invalidRename("rename.an.ambiguous.usage.prevents.a.safe.rename")
                    sites.add(Edit(part.candidate.source, part.offset))
                    pending.addAll(linked.getValue(symbol))
                }
                sites.addAll(references[symbol].orEmpty())
            }
            val edits = sites.toMutableList()

            if ((unresolved.isNotEmpty() || builtinReplies.isNotEmpty()) &&
                !verifyWithCompiler(candidates, declaration, edits, unresolved, builtinReplies, name, replacement)
            ) {
                throw invalidRename("rename.slangd.could.not.verify.the.rename")
            }

            // A verified reference already proves the declaration. Ask for symbols only if it still needs proof.
            val source = origin.source
            if (declaration.verifiedOrigin == null && edits.size == 1 &&
                !declarations.contains(source.file, source.document, source.stamp, origin.text, declaration.offset, source::check)) {
                throw invalidRename(
                    "rename.slangd.could.not.verify.this.declaration.rename.is.unavailable.for.this.symbol")
            }

            return edits
        }

        private fun verifyWithCompiler(
            candidates: List<SearchSource>,
            declaration: Declaration,
            edits: MutableList<Edit>,
            unresolved: Set<Site>,
            builtinReplies: Set<Site>,
            name: String,
            replacement: String,
        ): Boolean {
            val project = declaration.candidate.source.file.project
            val target = Site(declaration.candidate.source.file.virtualFile, declaration.offset)
            // Files containing only verified, unrelated symbols need not compile as standalone modules.
            val checked = unresolved.mapTo(linkedSetOf(), Site::file)
            builtinReplies.mapTo(checked) { it.file }
            edits.mapTo(checked) { it.source.file.virtualFile }
            val local = if (checked.singleOrNull() == target.file) {
                CompilerBindingProbe.privateField(project, target, declaration.candidate.text)
            } else {
                null
            }
            val probe = local ?: CompilerBindingProbe.capture(project) ?: return false
            val isolated = edits.all { it.source.file.virtualFile == target.file } && probe.isolatedEntry(target.file)
            if (isolated) checked.retainAll(setOf(target.file))
            val relevant = if (isolated) listOf(declaration.candidate) else candidates
            val marks = probe.declarationStarts(relevant.flatMap { candidate ->
                candidate.offsets.map { Site(candidate.source.file.virtualFile, it) }
            })
            val targetMark = marks[target] ?: return false
            val byFile = candidates.associateBy { it.source.file.virtualFile }
            val original = probe.bindings(name, marks, checked) ?: return false
            val boundToTarget = original.filterValues { target in it }.keys
            for (site in unresolved + builtinReplies) {
                if (site.file !in checked) continue
                val bound = original[site]?.singleOrNull()
                when {
                    bound == target -> edits.add(Edit(byFile.getValue(site.file).source, site.offset))
                    site in marks || bound in marks -> Unit
                    site in builtinReplies && site !in original -> Unit
                    else -> return false
                }
            }
            val updated = edits.mapTo(hashSetOf()) { (source, offset) -> Site(source.file.virtualFile, offset) }
            // The marker must account for every edited use. Unexpected uses can include macro expansions.
            if (boundToTarget != updated - target || boundToTarget.any { original[it] != setOf(target) }) return false

            val replacements = updated.groupBy({ it.file }, { it.offset }).mapValues { (_, offsets) -> offsets.sorted() }
            val delta = replacement.length - name.length
            val expected = boundToTarget.mapTo(hashSetOf()) { site ->
                site.copy(offset = site.offset + replacements.getValue(site.file).count { it < site.offset } * delta)
            }
            val proposed = probe.bindings(
                name, mapOf(target to targetMark), if (isolated) checked else checked + probe.filesWithName(replacement),
                replacements, replacement,
            ) ?: return false
            return proposed.keys == expected
        }

        private fun invalidRename(
            @PropertyKey(resourceBundle = "messages.SlangBundle") messageKey: String
        ): IllegalArgumentException {
            return IllegalArgumentException(SlangBundle.message(messageKey))
        }
    }
}
