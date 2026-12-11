package slanglsp.highlighting

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.impl.analysis.FileHighlightingSettingListener
import com.intellij.codeInsight.daemon.impl.analysis.HighlightingLevelManager
import com.intellij.ide.PowerSaveMode
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.platform.lsp.api.LspClient
import com.intellij.psi.PsiManager
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SemanticTokensParams
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.analysis.EditorIncludeInputs
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.configuredIncludePaths
import slanglsp.language.SlangFileType
import slanglsp.server.nativeclient.BackgroundLspRequests
import slanglsp.server.nativeclient.NativeVerification
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.server.nativeclient.sendSourceAnalysis
import slanglsp.server.nativeclient.serverStatusChanged
import slanglsp.settings.project.ProjectSettings

/** One latest-revision worker for the visible editors, independent of daemon passes. */
@Service(Service.Level.PROJECT)
internal class SemanticHighlighting(private val project: Project, scope: CoroutineScope) : Disposable {
    private data class Source(
        val file: VirtualFile,
        val document: Document,
        val stamp: Long,
        val url: String,
        val revision: SemanticEditorColors.Revision,
        val text: CharSequence,
        val client: LspClient,
        val snapshotPaths: Set<Path>? = null,
    )

    private class Attempt(val source: Source, val job: Job)

    private val editors = FileEditorManager.getInstance(project)
    private val documents = FileDocumentManager.getInstance()
    private val files = ProjectFileIndex.getInstance(project)
    private val psi = PsiManager.getInstance(project)
    private val gate = project.service<BackgroundLspRequests>()
    private val settings = ProjectSettings.getInstance(project)
    @Volatile private var sourceSettings = settings.sourceAnalysisSettings()
    private val changes = AtomicLong()
    private val environment = AtomicLong()
    private val projectDependencies = AtomicLong()
    private val externalDependencies = AtomicLong()
    private val active = AtomicReference<Attempt>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val painting = SemanticEditorColors(project)
    private val includes = project.service<EditorIncludeInputs>()
    private val worker: Job

    init {
        val connection = project.messageBus.connect(this)
        connection.subscribe(serverStatusChanged, Runnable {
            invalidate()
            onEdt(painting::clear)
        })
        connection.subscribe(FileHighlightingSettingListener.SETTING_CHANGE, FileHighlightingSettingListener { root, _ ->
            val file = root.containingFile?.virtualFile ?: return@FileHighlightingSettingListener
            onEdt {
                if (!canPaint(file)) painting.clear(file)
                wake()
            }
        })
        connection.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = invalidate()
        })
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) = editorChanged(file)

            override fun selectionChanged(event: FileEditorManagerEvent) {
                wake()
            }

            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                onEdt {
                    if (!source.isFileOpen(file)) {
                        painting.clear(file)
                        includes.forget(file)
                    }
                }
                editorChanged(file)
            }
        })
        val localChanges = service<LocalSourceChanges>()
        localChanges.onChange(this) { file ->
            onEdt { if (file == null) painting.clear() else painting.clearEdited(file) }
            // Imports may come from additional search paths or another open module.
            invalidate(dependenciesOnly = file != null, projectChanged = file?.let(files::isInContent) == true)
        }
        localChanges.onBufferInvalidation(this) { file ->
            if (file != null && file.fileType !== SlangFileType && includes.hasWatchedPaths &&
                includes.markChanged(listOf(file.toNioPath()))
            ) {
                invalidate(dependenciesOnly = true, projectChanged = files.isInContent(file))
            }
        }
        settings.onChange(this) {
            val current = settings.sourceAnalysisSettings()
            if (sourceSettings !== current) {
                sourceSettings = current
                invalidate()
            }
        }
        val application = ApplicationManager.getApplication().messageBus.connect(this)
        application.subscribe(PowerSaveMode.TOPIC, PowerSaveMode.Listener {
            onEdt {
                if (PowerSaveMode.isEnabled()) painting.clear()
                wake()
            }
        })
        application.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun before(events: List<VFileEvent>) {
                // Membership can no longer be queried on the old side of these events afterward.
                if (events.any {
                        (it is VFileDeleteEvent || it is VFileMoveEvent || it is VFilePropertyChangeEvent) &&
                            affectsSources(it) && inProject(it)
                    }
                ) invalidate(dependenciesOnly = true, projectChanged = true)
            }

            override fun after(events: List<VFileEvent>) {
                val changedIncludes = includes.hasWatchedPaths && includes.markChanged(events.flatMap(::changedPaths))
                if (changedIncludes || events.any(::affectsSources)) {
                    val projectChanged = events.any { inProject(it) && (changedIncludes || affectsSources(it)) }
                    invalidate(dependenciesOnly = true, projectChanged = projectChanged)
                }
            }
        })
        worker = scope.launch(Dispatchers.Default) { refreshVisibleEditors() }
        wake()
    }

    override fun dispose() {
        worker.cancel()
        changed.cancel()
        onEdt(painting::clear)
    }

    private fun onEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            action()
        } else {
            application.invokeLater({ if (!project.isDisposed) action() }, ModalityState.any(), project.disposed)
        }
    }

    private fun editorChanged(file: VirtualFile) {
        if (file.isInLocalFileSystem && file.fileType === SlangFileType && documents.isFileModified(file)) {
            invalidate(dependenciesOnly = true, projectChanged = files.isInContent(file))
        } else {
            wake()
        }
    }

    private fun affectsSources(event: VFileEvent): Boolean {
        if (event.fileSystem.protocol != "file") return false
        if (event is VFilePropertyChangeEvent && !event.isRename &&
            event.propertyName != VirtualFile.PROP_SYMLINK_TARGET && event.propertyName != VirtualFile.PROP_CHILDREN_CASE_SENSITIVITY
        ) return false

        val file = event.file
        val slang = file?.fileType === SlangFileType
        if (slang && event is VFileContentChangeEvent &&
            !event.isFromRefresh && documents.isFileModified(event.file)
        ) {
            // LocalSourceChanges also emits the Slang document's save notification.
            return false
        }
        if (slang || affectedPath(event.path)) return true
        if (event is VFileMoveEvent && affectedPath(event.oldPath)) return true
        if (event is VFilePropertyChangeEvent && event.isRename && affectedPath(event.oldPath)) return true

        // Includes can have arbitrary extensions. Include directory creation and removal as well.
        return inProject(event)
    }

    private fun inProject(event: VFileEvent): Boolean =
        event.file?.let(files::isInContent) == true || event is VFileCreateEvent && files.isInContent(event.parent)

    private fun affectedPath(path: String): Boolean {
        if (path.isSlangPath()) return true
        val candidate = Path.of(path).normalize()
        return includes.watches(candidate) ||
            project.configuredIncludePaths(sourceSettings.additionalIncludePaths.asSequence().filterNotNull()).any {
                candidate.startsWith(it) || it.startsWith(candidate)
            }
    }

    private fun changedPaths(event: VFileEvent): List<Path> {
        if (event.fileSystem.protocol != "file") return emptyList()

        return when (event) {
            is VFileContentChangeEvent -> {
                if (!event.isFromRefresh && event.file.fileType === SlangFileType && documents.isFileModified(event.file)) {
                    // This buffer is already synchronized by the live client's document changes.
                    emptyList()
                } else {
                    listOf(Path.of(event.path))
                }
            }
            is VFileMoveEvent -> listOf(Path.of(event.oldPath), Path.of(event.path))
            is VFileCopyEvent -> listOf(event.newParent.toNioPath().resolve(event.newChildName))
            is VFilePropertyChangeEvent -> when {
                event.isRename -> listOf(Path.of(event.oldPath), Path.of(event.path))
                event.propertyName == VirtualFile.PROP_SYMLINK_TARGET ||
                    event.propertyName == VirtualFile.PROP_CHILDREN_CASE_SENSITIVITY -> listOf(Path.of(event.path))
                else -> emptyList()
            }
            else -> listOf(Path.of(event.path))
        }
    }

    private fun invalidate(dependenciesOnly: Boolean = false, projectChanged: Boolean = false) {
        if (dependenciesOnly) {
            if (projectChanged) projectDependencies.incrementAndGet() else externalDependencies.incrementAndGet()
        } else {
            environment.incrementAndGet()
        }
        changes.incrementAndGet()
        active.get()?.let { if (!isCurrent(it.source)) it.job.cancel() }
        wake()
    }

    private fun wake() {
        changed.trySend(Unit)
    }

    private suspend fun CoroutineScope.refreshVisibleEditors() {
        while (changed.receiveCatching().isSuccess) {
            while (withTimeoutOrNull(EDIT_SETTLE) { changed.receive() } != null) {
                // Let IntelliJ send didOpen/didChange and combine edits before starting a full request.
            }
            val settled = changes.get()
            val attempted = mutableSetOf<VirtualFile>()
            while (changes.get() == settled) {
                val candidate = withContext(Dispatchers.EDT) { nextSource(settled, attempted) } ?: break
                attempted.add(candidate.file)
                val source = readAction {
                    if (!editors.isFileOpen(candidate.file) || !isCurrent(candidate)) return@readAction null

                    val inputs = includes.select(candidate.file, candidate.document)
                    val revision = when (inputs.scope) {
                        EditorIncludeInputs.Scope.STANDALONE -> candidate.revision.copy(project = null, external = null)
                        EditorIncludeInputs.Scope.PROJECT -> candidate.revision.copy(external = null)
                        EditorIncludeInputs.Scope.WORKSPACE -> candidate.revision
                    }
                    candidate.copy(revision = revision, snapshotPaths = inputs.snapshotPaths)
                } ?: continue
                val request = launch(start = CoroutineStart.LAZY) {
                    val colors = analyze(source) ?: return@launch
                    withContext(Dispatchers.EDT) {
                        if (!project.isDisposed && isCurrent(source) && editors.isFileOpen(source.file) && canPaint(source.file)) {
                            painting.publish(source.file, source.document, source.revision, colors)
                        }
                    }
                }
                val attempt = Attempt(source, request)
                active.set(attempt)
                try {
                    if (!isCurrent(source)) request.cancel()
                    request.join()
                } finally {
                    active.compareAndSet(attempt, null)
                }
            }
        }
    }

    private fun nextSource(settled: Long, attempted: Set<VirtualFile>): Source? {
        if (project.isDisposed || changes.get() != settled) return null
        val client = runningSlangClient(project) ?: return null
        val full = client.initializeResult?.capabilities?.semanticTokensProvider?.full ?: return null
        if (full.isLeft && full.left != true) return null

        val active = editors.selectedTextEditor?.document?.let(documents::getFile)
        val revision = currentRevision()
        for (file in listOfNotNull(active) + editors.selectedFiles) {
            if (file in attempted || !file.isValid || !client.descriptor.isSupportedFile(file)) continue
            val document = documents.getCachedDocument(file) ?: continue
            if (painting.isPainted(file, document, revision) || !canPaint(file)) continue
            return Source(file, document, document.modificationStamp, file.url, revision, document.immutableCharSequence, client)
        }
        return null
    }

    private fun isCurrent(source: Source): Boolean =
        source.file.isValid && source.file.url == source.url && source.document.modificationStamp == source.stamp &&
            source.revision.matches(currentRevision())

    private fun currentRevision() =
        SemanticEditorColors.Revision(environment.get(), projectDependencies.get(), externalDependencies.get())

    private fun canPaint(file: VirtualFile): Boolean {
        if (PowerSaveMode.isEnabled() || !file.isValid) return false
        val root = psi.findFile(file) ?: return false
        val level = HighlightingLevelManager.getInstance(project)
        return DaemonCodeAnalyzer.getInstance(project).isHighlightingAvailable(root) &&
            level.shouldInspect(root) && !level.runEssentialHighlightingOnly(root)
    }

    private suspend fun analyze(source: Source): Map<TextRange, TextAttributesKey>? {
        try {
            val legend = source.client.initializeResult?.capabilities?.semanticTokensProvider?.legend ?: return null
            source.snapshotPaths?.let { return analyzeIncludeSnapshot(source, legend, it) }

            val tokens = gate.refresh {
                val visible = withContext(Dispatchers.EDT) {
                    (editors.selectedFiles.contains(source.file) ||
                        editors.selectedTextEditor?.document === source.document) && canPaint(source.file)
                }
                if (!visible || !isCurrent(source)) return@refresh null
                withTimeoutOrNull(REQUEST_TIMEOUT) {
                    val params = SemanticTokensParams(source.client.getDocumentIdentifier(source.file))
                    source.client.sendSourceAnalysis(params.textDocument) { it.textDocumentService.semanticTokensFull(params) }
                }
            } ?: return null
            if (!isCurrent(source)) return null

            localColors(source, legend, tokens.data)?.let { return it }
            val symbols = gate.refresh { if (isCurrent(source)) declarationSymbols(source) else emptyList() }
            if (!isCurrent(source)) return null
            return semanticHighlights(source.text, legend, tokens.data, symbols)
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LOG.debug("Slang semantic highlighting unavailable", failure)
            return null
        }
    }

    private fun localColors(source: Source, legend: SemanticTokensLegend, tokens: List<Int>): Map<TextRange, TextAttributesKey>? =
        if (sourceSettings.predefinedMacros.none { !it.isNullOrBlank() }) localSemanticHighlights(source.text, legend, tokens)
        else null

    private suspend fun analyzeIncludeSnapshot(
        source: Source,
        legend: SemanticTokensLegend,
        paths: Set<Path>,
    ): Map<TextRange, TextAttributesKey>? =
        withTimeoutOrNull(REQUEST_TIMEOUT) {
            // The live slangd workspace does not reload a changed header that it never opened.
            project.service<NativeVerification>().withSnapshot(source.file, source.document, source.stamp, paths) { snapshot ->
                val tokens = snapshot.send { server, identifier ->
                    server.textDocumentService.semanticTokensFull(SemanticTokensParams(identifier)).await()
                } ?: return@withSnapshot null
                localColors(source, legend, tokens.data)
                    ?: semanticHighlights(source.text, legend, tokens.data, snapshot.documentSymbols()?.nested.orEmpty())
            }
        }

    private suspend fun declarationSymbols(source: Source): List<DocumentSymbol> {
        return try {
            withTimeoutOrNull(REQUEST_TIMEOUT) {
                readAction {
                    if (isCurrent(source)) {
                        psi.findFile(source.file)?.let {
                            DocumentSymbolRequests.get(it, source.document, source.stamp, batch = false)
                        }
                    } else {
                        null
                    }
                }?.await()?.nested
            }.orEmpty()
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LOG.debug("Slang field declarations unavailable", failure)
            emptyList()
        }
    }

    private companion object {
        val LOG = Logger.getInstance(SemanticHighlighting::class.java)
    }
}

private val EDIT_SETTLE = 180.milliseconds
private val REQUEST_TIMEOUT = 1.seconds

private fun String.isSlangPath(): Boolean =
    endsWith(".slang", ignoreCase = true) || endsWith(".slangh", ignoreCase = true) ||
        endsWith(".slang.md", ignoreCase = true) || endsWith(".slang-module", ignoreCase = true)
