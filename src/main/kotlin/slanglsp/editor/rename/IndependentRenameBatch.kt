package slanglsp.editor.rename

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.usageView.UsageInfo
import com.intellij.usageView.UsageViewUtil
import java.util.concurrent.CompletionException
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.ProjectSourceRevision
import slanglsp.analysis.projectSourceRevision
import slanglsp.compiler.CompilerLookups
import slanglsp.editor.navigation.IndexedSourceFiles
import slanglsp.editor.navigation.SymbolLocation
import slanglsp.editor.navigation.UsageCandidates
import slanglsp.editor.navigation.UsageSearch
import slanglsp.server.ServerSettings
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.protocol.DocumentUris
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

/** Verifies independent edits together and checks their bindings on the proposed text before writing. */
internal class IndependentRenameBatch private constructor(
    private val project: Project,
    private val snapshot: Snapshot,
    private val plans: List<FilePlan>,
) {
    private class Source(val file: PsiFile, val virtualFile: VirtualFile, val document: Document) {
        val uri = DocumentUris.fileUri(virtualFile)
        val stamp = document.modificationStamp
        val text = document.immutableCharSequence

        fun isCurrent(): Boolean =
            file.isValid && virtualFile.isValid && document.modificationStamp == stamp &&
                uri == DocumentUris.fileUri(virtualFile)
    }

    private data class Target(val file: PsiFile, val offset: Int, val oldName: String, val newName: String)
    private data class Edit(val offset: Int, val target: Target)
    private data class FilePlan(val source: Source, val edits: List<Edit>)

    private class Snapshot(
        val sources: List<Source>,
        val targets: List<Target>,
        val revision: ProjectSourceRevision,
        val indexing: Long,
        val server: Long,
        val settings: SourceAnalysisSettings,
    ) {
        fun isCurrent(project: Project): Boolean {
            if (project.isDisposed) return false

            val dumb = DumbService.getInstance(project)
            return !dumb.isDumb && dumb.modificationTracker.modificationCount == indexing &&
                ServerSettings.semanticGeneration(project) == server &&
                ProjectSettings.getInstance(project).sourceAnalysisSettings() === settings &&
                projectSourceRevision(project) == revision && sources.all(Source::isCurrent)
        }
    }

    /** A null result leaves the regular rename path in charge of previews, warnings, and changed sources. */
    @Suppress("UnstableApiUsage")
    fun apply(): List<Document>? {
        if (!snapshot.isCurrent(project) || ModuleManager.getInstance(project).unloadedModuleDescriptions.isNotEmpty()) {
            return null
        }
        val usages = plans.map { (source, edits) ->
            val edit = edits.first()
            UsageInfo(source.file, edit.offset, edit.offset + edit.target.oldName.length)
        }.toTypedArray()
        if (UsageViewUtil.reportNonRegularUsages(usages, project) || UsageViewUtil.hasReadOnlyUsages(usages)) {
            return null
        }

        var applied = false
        WriteCommandAction.runWriteCommandAction(project, SlangBundle.message("rename.command.batch"), null, {
            if (snapshot.isCurrent(project) && snapshot.sources.mapTo(hashSetOf(), Source::virtualFile) ==
                IndexedSourceFiles.inProject(project) && plans.all { it.source.file.isWritable && it.source.document.isWritable }) {
                CommandProcessor.getInstance().markCurrentCommandAsGlobal(project)
                for ((source, edits) in plans) {
                    for ((offset, target) in edits.asReversed()) {
                        source.document.replaceString(offset, offset + target.oldName.length, target.newName)
                    }
                }
                PsiDocumentManager.getInstance(project).commitAllDocuments()
                applied = true
            }
        })
        return plans.map { it.source.document }.takeIf { applied }
    }

    companion object {
        fun collect(project: Project, requests: List<VerifiedRenameHandler.RenameUi.Request>): IndependentRenameBatch? {
            if (requests.size < 2) return null

            val snapshot = capture(project, requests) ?: return null
            val targets = snapshot.targets.associateBy(Target::oldName)
            val newNames = targets.values.mapTo(hashSetOf(), Target::newName)
            val plans = snapshot.sources.mapNotNull { source ->
                ProgressManager.checkCanceled()
                // Include raw text here: a replacement spelling in a string or attribute can have meaning too.
                if (!CompilerLookups.hasNoFileLookups(source.text, MAX_BATCH_CHARACTERS) ||
                    unsupportedLookup.containsMatchIn(source.text) || newNames.any(source.text::contains)) {
                    return null
                }
                val offsets = UsageCandidates.index(source.text, targets.keys)
                val local = snapshot.targets.filter { it.file === source.file }
                val edits = offsets.flatMap { (name, sites) ->
                    val target = targets.getValue(name)
                    if (target.file !== source.file || target.offset !in sites) return null
                    sites.map { Edit(it, target) }
                }.sortedBy(Edit::offset)
                if (local.any { it.oldName !in offsets }) return null

                if (edits.isEmpty()) null else FilePlan(source, edits)
            }

            val requestsService = project.service<NativeNavigationRequests>()
            fun current() = runReadActionBlocking { snapshot.isCurrent(project) }
            val verified = try {
                AnalysisDeadline.open().use {
                    // Finish verifying the original workspace before sending any speculative document.
                    plans.all { verify(requestsService, it, proposed = false, ::current) } &&
                        plans.all { verify(requestsService, it, proposed = true, ::current) }
                }
            } catch (_: CompletionException) {
                false
            }
            return if (verified && current()) IndependentRenameBatch(project, snapshot, plans) else null
        }

        private fun capture(project: Project, requests: List<VerifiedRenameHandler.RenameUi.Request>): Snapshot? =
            runReadActionBlocking {
                val dumb = DumbService.getInstance(project)
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                if (project.isDisposed || dumb.isDumb || settings.predefinedMacros.isNotEmpty()) return@runReadActionBlocking null

                val targets = requests.map { request ->
                    val element = request.resolve()?.takeIf { it.isValid && it.isWritable } ?: return@runReadActionBlocking null
                    val name = element.text
                    if (!RenamePlan.validName(name) || !RenamePlan.validName(request.replacement) ||
                        name.startsWith("__") || request.replacement.startsWith("__")) {
                        return@runReadActionBlocking null
                    }
                    Target(element.containingFile, element.textOffset, name, request.replacement)
                }
                // No overlaps, rename chains, or two declarations competing for the same name.
                if (targets.flatMap { listOf(it.oldName, it.newName) }.toSet().size != targets.size * 2) {
                    return@runReadActionBlocking null
                }

                val files = IndexedSourceFiles.inProject(project)
                if (files.size > MAX_BATCH_FILES || targets.any { it.file.virtualFile !in files }) return@runReadActionBlocking null
                val psi = PsiManager.getInstance(project)
                val documents = FileDocumentManager.getInstance()
                val psiDocuments = PsiDocumentManager.getInstance(project)
                var remaining = MAX_BATCH_CHARACTERS
                val sources = files.map { file ->
                    ProgressManager.checkCanceled()
                    if (!file.isInLocalFileSystem || file.canonicalPath != file.path || file.length > MAX_BATCH_CHARACTERS ||
                        !file.name.endsWith(".slang", ignoreCase = true)) return@runReadActionBlocking null
                    val document = documents.getDocument(file) ?: return@runReadActionBlocking null
                    val sourceFile = psi.findFile(file) ?: return@runReadActionBlocking null
                    remaining -= document.textLength
                    if (remaining < 0 || !psiDocuments.isCommitted(document)) return@runReadActionBlocking null
                    Source(sourceFile, file, document)
                }
                Snapshot(
                    sources, targets, projectSourceRevision(project), dumb.modificationTracker.modificationCount,
                    ServerSettings.semanticGeneration(project), settings,
                )
            }

        private fun verify(
            requests: NativeNavigationRequests,
            plan: FilePlan,
            proposed: Boolean,
            current: () -> Boolean,
        ): Boolean {
            if (!current()) return false

            val source = plan.source
            val offsets = HashMap<Edit, Int>(plan.edits.size)
            val document = if (proposed) {
                val text = buildString(source.text.length) {
                    var previous = 0
                    for (edit in plan.edits) {
                        ProgressManager.checkCanceled()
                        val (offset, target) = edit
                        append(source.text, previous, offset)
                        offsets[edit] = length
                        append(target.newName)
                        previous = offset + target.oldName.length
                    }
                    append(source.text, previous, source.text.length)
                }
                // The live document and PSI stay on the original revision.
                DocumentImpl(text)
            } else {
                plan.edits.associateTo(offsets) { it to it.offset }
                source.document
            }
            val stamp = document.modificationStamp
            val refs = plan.edits.filter { it.offset != it.target.offset }
            val declarations = plan.edits.filter { it.offset == it.target.offset }.associateBy(Edit::target)
            val referenced = refs.mapTo(hashSetOf(), Edit::target)
            val expected = runReadActionBlocking {
                if (!source.isCurrent()) return@runReadActionBlocking null
                declarations.mapValues { (_, edit) -> SymbolLocation.at(source.uri, document, offsets.getValue(edit)) }
            } ?: return false

            for (window in refs.chunked(UsageSearch.DEFINITION_WINDOW)) {
                if (!current()) return false
                requests.verificationDefinitions(source.virtualFile, document, stamp, window.map(offsets::getValue)).use { batch ->
                    for ((index, edit) in window.withIndex()) {
                        // Plain files need no position repair. Unexpected or ambiguous replies go through the ordinary path.
                        val locations = AnalysisDeadline.await(batch.replies[index]) ?: return false
                        val declaration = expected.getValue(edit.target)
                        if (locations.isEmpty() || locations.any {
                                val position = it.range?.start
                                DocumentUris.normalizeUri(it.uri) != declaration.uri ||
                                    position?.line != declaration.line || position.character != declaration.character
                            }) {
                            return false
                        }
                    }
                }
            }
            for ((target, declaration) in declarations) {
                if (target in referenced) continue
                if (!current()) return false
                val offset = offsets.getValue(declaration)
                val name = if (proposed) target.newName else target.oldName
                val declarations = RenameDeclarations(name)
                if (!declarations.contains(source.file, document, stamp, document.immutableCharSequence, offset, ProgressManager::checkCanceled)) {
                    return false
                }
            }
            return true
        }
    }
}

private const val MAX_BATCH_FILES = 32
private const val MAX_BATCH_CHARACTERS = 512 * 1024
private val unsupportedLookup = Regex("""\b(?:include|module|using|__exported)\b""")
