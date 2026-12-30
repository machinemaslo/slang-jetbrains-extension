package slanglsp.editor.navigation.impact

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.usageView.UsageInfo
import com.intellij.usages.Usage
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.hasSourceName
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderTargets
import slanglsp.build.ShaderVariant
import slanglsp.build.discoveryTracker
import slanglsp.build.effectiveVariant
import slanglsp.editor.navigation.UsagePositionPresentation
import slanglsp.editor.navigation.refreshCodeVision
import slanglsp.editor.navigation.shaders.ShaderKind
import slanglsp.editor.navigation.shaders.ShaderNavigationItem
import slanglsp.editor.navigation.shaders.ShaderSymbol
import slanglsp.language.dependencies.ShaderDependencies
import slanglsp.language.directiveAwareTokens
import slanglsp.server.ServerSettings
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

internal class ImpactHint(
    val range: TextRange,
    val declaration: String?,
    val items: List<ShaderNavigationItem>,
    val paths: Map<ShaderNavigationItem, ImpactPath> = emptyMap(),
    val compilationOnly: Set<VirtualFile> = emptySet(),
    val isFunction: Boolean = false,
)

private val impactKey = Key.create<ImpactAnalysis.Snapshot>("slang.shader.impact")

/** Inheritance has already been applied to paths, macros and workspace lookup. */
internal fun SourceAnalysisSettings.sameSourceInputs(other: SourceAnalysisSettings): Boolean =
    copy(inheritProjectSettings = other.inheritProjectSettings) == other

/** The daemon only requests a snapshot. Never wait for indexing or slangd inside the highlighting pass. */
@Service(Service.Level.PROJECT)
internal class ImpactAnalysis(private val project: Project, private val scope: CoroutineScope) {
    internal data class Revision(
        val stamp: Long,
        val sources: ProjectSlangChanges.Revision,
        val settings: SourceAnalysisSettings,
        val indexing: Long,
        val discovery: Long,
        val dependencies: Long,
        val server: Long,
        val running: Boolean,
    )

    internal class Snapshot(@Volatile var revision: Revision) {
        var job: Job? = null
        @Volatile
        var hints: List<ImpactHint> = emptyList()
    }

    private val changes = project.service<ProjectSlangChanges>()
    private val discovery = discoveryTracker(project)
    private val dumb = DumbService.getInstance(project)
    private val settings = ProjectSettings.getInstance(project)
    private val documents = PsiDocumentManager.getInstance(project)

    private fun revision(document: Document) = Revision(
        document.modificationStamp, changes.indexRevision(), settings.sourceAnalysisSettings(),
        dumb.modificationTracker.modificationCount, discovery.modificationCount,
        project.getServiceIfCreated(ShaderCompiler::class.java)?.dependencyRevision ?: 0L,
        ServerSettings.analysisGeneration(project), runningSlangClient(project) != null,
    )

    fun current(file: PsiFile, document: Document, snapshot: Snapshot): Boolean =
        !project.isDisposed && file.isValid && !dumb.isDumb && file.getUserData(impactKey) === snapshot &&
            snapshot.revision == revision(document)

    @Synchronized
    fun snapshot(file: PsiFile, document: Document): Snapshot? {
        if (dumb.isDumb || file.virtualFile?.isInLocalFileSystem != true || !documents.isCommitted(document)) return null
        val previous = file.getUserData(impactKey)
        val revision = revision(document)
        if (previous?.revision == revision) return previous
        previous?.job?.cancel()
        val snapshot = Snapshot(revision)
        file.putUserData(impactKey, snapshot)
        snapshot.job = scope.launch {
            delay(250.milliseconds)
            val compiler = project.service<ShaderCompiler>()
            compiler.awaitDependencies()
            fun valid() = current(file, document, snapshot)
            val inputs = constrainedReadAction(
                ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project),
            ) {
                // Restoration may advance the evidence revision while this request is waiting.
                // Adopt it before scanning, without accepting edits or a replaced snapshot.
                snapshot.revision = revision.copy(dependencies = compiler.dependencyRevision)
                if (valid()) inputs(file, document, compiler.consumers(file.virtualFile)) else null
            } ?: return@launch

            val declarations = if (revision.running && inputs.items.isNotEmpty()) {
                try {
                    verifiedDeclarations(inputs.files, inputs.items, ::valid)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    LOG.debug("Shader source paths unavailable", failure)
                    emptyList()
                }
            } else {
                emptyList()
            }
            val hints = readAction {
                if (!valid()) return@readAction emptyList()
                val fileHint = inputs.fileHint ?: return@readAction declarations
                val line = document.getLineNumber(fileHint.range.startOffset)
                // A declaration at the very top of a file should get the more specific action.
                if (declarations.any { document.getLineNumber(it.range.startOffset) == line }) declarations
                else listOf(fileHint) + declarations
            }
            if (hints.isEmpty()) return@launch
            withContext(Dispatchers.EDT) {
                currentCoroutineContext().ensureActive()
                if (valid()) {
                    snapshot.hints = hints
                    refreshCodeVision(file, document, this@ImpactAnalysis)
                }
            }
        }
        return snapshot
    }

    private class Inputs(val files: List<PsiFile>, val items: List<ShaderNavigationItem>, val fileHint: ImpactHint?)

    private fun inputs(file: PsiFile, document: Document, consumers: Set<VirtualFile>): Inputs? {
        val first = directiveAwareTokens(document.immutableCharSequence).firstOrNull() ?: return null
        val manager = PsiManager.getInstance(project)
        // Derive roots and intermediate modules from the same verified walk. A depfile alone
        // identifies a compilation unit, never a semantic edge or a particular entry point.
        val verified = ShaderDependencies.verifiedFiles(file)
        val extra = consumers.filterTo(hashSetOf()) {
            it != file.virtualFile && it !in verified
        }
        val files = listOf(file) + verified.sortedBy { it.path }.mapNotNull(manager::findFile)
        val candidates = files + extra.sortedBy { it.path }.mapNotNull(manager::findFile)
        val state = settings.state
        val variant = state.shaderBuilds.active
        val analysis = settings.sourceAnalysisSettings()
        val compatible = mutableMapOf<ShaderVariant, Boolean>()
        val targets = ShaderTargets.active(project, candidates.flatMap { source ->
            ProgressManager.checkCanceled()
            // Both the dependency walk and slangd use the current project configuration.
            ShaderTargets.declared(source).filter { target ->
                val recipe = effectiveVariant(project, target, variant)
                recipe == variant || compatible.getOrPut(recipe) {
                    state.sourceAnalysisSettings(recipe).sameSourceInputs(analysis)
                }
            }
        }, variant).groupBy(ShaderTarget::file)
        val items = candidates.flatMap { source ->
            val entries = targets[source.virtualFile] ?: return@flatMap emptyList()
            val text = documents.getDocument(source) ?: return null
            entries.groupBy(ShaderTarget::offset).map { (offset, stages) ->
                val target = stages.first()
                val symbol = ShaderSymbol(
                    ShaderKind.ENTRY, target.entry, offset, text.getLineNumber(offset) + 1, null, stages.map(ShaderTarget::stage),
                )
                ShaderNavigationItem(project, target.file, symbol)
            }
        }
        if (items.isEmpty()) return null
        val external = items.filter { it.file != file.virtualFile }
        val hint = if (external.isEmpty()) null else ImpactHint(
            TextRange(first.start, first.end), null, external, compilationOnly = extra,
        )
        return Inputs(files, items.filterNot { it.file in extra }, hint)
    }

    /** One source range per shader, including shaders sharing the same final call site. */
    fun showUsages(file: PsiFile, document: Document, snapshot: Snapshot, hint: ImpactHint) {
        scope.launch {
            val rows = readAction {
                if (!current(file, document, snapshot)) return@readAction null
                val manager = PsiManager.getInstance(project)
                hint.items.mapNotNull { item ->
                    ProgressManager.checkCanceled()
                    if (item.file in hint.compilationOnly) return@mapNotNull null
                    val source = manager.findFile(item.file) ?: return@mapNotNull null
                    val offset = item.symbol.offset
                    if (!source.viewProvider.contents.hasSourceName(offset, item.name)) return@mapNotNull null
                    UsagePositionPresentation(UsageInfo(source, offset, offset + item.name.length))
                }.toTypedArray<Usage>()
            } ?: return@launch
            if (rows.isEmpty()) return@launch
            withContext(Dispatchers.EDT) {
                currentCoroutineContext().ensureActive()
                if (!current(file, document, snapshot)) return@withContext
                val presentation = UsageViewPresentation().apply {
                    searchString = hint.declaration ?: file.name
                    tabText = message("vision.impact.results", searchString)
                    tabName = tabText
                    isMergeDupLinesAvailable = false
                    isNonCodeUsageAvailable = false
                }
                UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, rows, presentation)
            }
        }
    }

    private companion object {
        val LOG = Logger.getInstance(ImpactAnalysis::class.java)
    }
}
