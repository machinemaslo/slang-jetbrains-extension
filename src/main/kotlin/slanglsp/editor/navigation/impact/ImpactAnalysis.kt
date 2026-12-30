package slanglsp.editor.navigation.impact

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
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
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

internal class ImpactHint(
    val range: TextRange,
    val items: List<ShaderNavigationItem>,
    val compilationOnly: Set<VirtualFile>,
) {
    val hasCompilerDependencies = items.any { it.file in compilationOnly }
}

private val impactKey = Key.create<ImpactAnalysis.Snapshot>("slang.shader.impact")

/** Inheritance has already been applied to paths, macros and workspace lookup. */
internal fun SourceAnalysisSettings.sameSourceInputs(other: SourceAnalysisSettings): Boolean =
    copy(inheritProjectSettings = other.inheritProjectSettings) == other

/** The daemon only requests a snapshot. Never wait for indexing or compiler dependencies inside the highlighting pass. */
@Service(Service.Level.PROJECT)
internal class ImpactAnalysis(private val project: Project, private val scope: CoroutineScope) {
    internal data class Revision(
        val stamp: Long,
        val sources: ProjectSlangChanges.Revision,
        val settings: SourceAnalysisSettings,
        val indexing: Long,
        val discovery: Long,
        val dependencies: Long,
    )

    internal class Snapshot(@Volatile var revision: Revision) {
        var job: Job? = null
        @Volatile
        var hint: ImpactHint? = null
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
            val hint = constrainedReadAction(
                ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project),
            ) {
                // Restoration may advance the evidence revision while this request is waiting.
                // Adopt it before scanning, without accepting edits or a replaced snapshot.
                snapshot.revision = revision.copy(dependencies = compiler.dependencyRevision)
                if (valid()) fileHint(file, document, compiler.consumers(file.virtualFile)) else null
            } ?: return@launch

            withContext(Dispatchers.EDT) {
                currentCoroutineContext().ensureActive()
                if (valid()) {
                    snapshot.hint = hint
                    refreshCodeVision(file, document, this@ImpactAnalysis)
                }
            }
        }
        return snapshot
    }

    private fun fileHint(file: PsiFile, document: Document, consumers: Set<VirtualFile>): ImpactHint? {
        val verified = ShaderDependencies.verifiedFiles(file)
        val extra = consumers.filterTo(hashSetOf()) {
            it != file.virtualFile && it !in verified
        }
        if (verified.isEmpty() && extra.isEmpty()) return null
        val first = directiveAwareTokens(document.immutableCharSequence).firstOrNull() ?: return null
        val manager = PsiManager.getInstance(project)
        val state = settings.state
        val variant = state.shaderBuilds.active
        val analysis = settings.sourceAnalysisSettings()
        val compatible = mutableMapOf<ShaderVariant, Boolean>()
        fun candidates(files: Set<VirtualFile>) = files.flatMap { candidate ->
            ProgressManager.checkCanceled()
            val source = manager.findFile(candidate) ?: return@flatMap emptyList()
            ShaderTargets.declared(source).filter { target ->
                val recipe = effectiveVariant(project, target, variant)
                recipe == variant || compatible.getOrPut(recipe) {
                    state.sourceAnalysisSettings(recipe).sameSourceInputs(analysis)
                }
            }
        }
        val targets = ShaderTargets.active(project, candidates(verified) + candidates(extra), variant)
            .groupBy(ShaderTarget::file)
        // Only files with visible entry points need ordering. Most importers can be libraries.
        val items = targets.keys.sortedWith(compareBy({ it in extra }, { it.path })).flatMap { source ->
            val entries = targets.getValue(source)
            val text = FileDocumentManager.getInstance().getDocument(source) ?: return null
            entries.groupBy(ShaderTarget::offset).map { (offset, stages) ->
                val target = stages.first()
                val symbol = ShaderSymbol(
                    ShaderKind.ENTRY, target.entry, offset, text.getLineNumber(offset) + 1, null, stages.map(ShaderTarget::stage),
                )
                ShaderNavigationItem(project, target.file, symbol)
            }
        }
        if (items.isEmpty()) return null
        return ImpactHint(TextRange(first.start, first.end), items, extra)
    }

    fun showUsages(file: PsiFile, document: Document, snapshot: Snapshot) {
        val hint = snapshot.hint ?: return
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
                    searchString = file.name
                    tabText = message("vision.impact.results", searchString)
                    tabName = tabText
                    isMergeDupLinesAvailable = false
                    isNonCodeUsageAvailable = false
                }
                UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, rows, presentation)
            }
        }
    }
}
