package slanglsp.build.validation

import com.intellij.ide.trustedProjects.TrustedProjectsListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.startup.ProjectActivity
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
import com.intellij.psi.PsiManager
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.TestOnly
import slanglsp.analysis.ProjectTrust
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderTargets
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.discoveryChanges
import slanglsp.build.hasStoredDependencies
import slanglsp.gpu.validation.StageSelection
import slanglsp.gpu.validation.pipelineDiagnostics
import slanglsp.language.SlangFileType
import slanglsp.build.engine.CompilerPriority
import slanglsp.settings.project.ProjectSettings

internal class ValidationStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.service<ShaderValidation>()
        restoreDependencies(project)
    }
}

private suspend fun restoreDependencies(project: Project) {
    if (!ProjectTrust.isTrusted(project)) return
    if (withContext(Dispatchers.IO) { hasStoredDependencies(project) } &&
        !project.isDisposed && ProjectTrust.isTrusted(project)
    ) {
        project.service<ShaderCompiler>()
    }
}

/** One pending set per project: cancelling a batch must not lose changes to earlier files. */
@Service(Service.Level.PROJECT)
internal class ShaderValidation(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val settings = ProjectSettings.getInstance(project)
    private val documents = FileDocumentManager.getInstance()
    private val pending = linkedSetOf<VirtualFile>()
    private val changes = MutableStateFlow(0L)
    private val problems = ValidationProblems(project)
    private val history = ValidationHistory()
    private val publications = MutableStateFlow(0L)
    private class LinkedStages(val revision: Long, val peers: Map<ShaderTarget, ValidationReport>)

    @Volatile private var linked = LinkedStages(-1L, emptyMap())
    val linkedRevision: Long get() = linked.revision
    @Volatile var stages = StageSelection()
        private set

    fun toggleStage(target: ShaderTarget) = synchronized(pending) {
        stages = stages.toggle(target)
        refreshDiagnostics()
    }

    fun linkedStage(report: ValidationReport): ValidationReport? {
        val snapshot = linked
        if (snapshot.revision != publications.value) return null
        return snapshot.peers[report.target]?.takeIf { it.variant == report.variant }
    }

    val revision = publications.asStateFlow()
    @Volatile var resetRevision = 0L
        private set

    /** Compiler invalidation can also arrive outside the pending-set lock. */
    internal fun refreshDiagnostics() {
        publications.update { it + 1 }
    }

    @Volatile private var options = settings.state.shaderBuilds
    private var analysis = settings.state.sourceAnalysisSettings(ShaderVariant())
    private val discovery = scope.launch(start = CoroutineStart.LAZY) {
        discoveryChanges(project).drop(1).collect {
            synchronized(pending) {
                history.clear()
                changes.value++
                refreshDiagnostics()
            }
            if (options.validation != ValidationMode.OFF) refreshOpenFiles()
        }
    }

    init {
        settings.onChange(this) {
            val state = settings.state
            val next = state.shaderBuilds
            val inputs = state.sourceAnalysisSettings(ShaderVariant())
            val refresh = synchronized(pending) {
                if (next == options && inputs == analysis) return@onChange
                val switched = options.active != next.active || inputs != analysis
                if (inputs != analysis) history.clear()
                else history.retain(next, options.validation)
                options = next
                analysis = inputs
                pending.clear()
                changes.value++
                refreshDiagnostics()
                switched && next.validation != ValidationMode.OFF
            }
            if (refresh) refreshOpenFiles()
        }
        watchFiles()
        scope.launch(Dispatchers.Default) {
            publications.collectLatest { revision ->
                val (issues, config, selection) = synchronized(pending) {
                    Triple(history.diagnostics(stages, options.active), options, stages)
                }
                val peers = mutableMapOf<ShaderTarget, ValidationReport>()
                val reports = if (selection.vertex != null && selection.fragment != null) {
                    readAction {
                        peers.clear()
                        selection.pipelineDiagnostics(project, issues, config.active) { vertex, fragment ->
                            peers[vertex.target] = fragment
                            peers[fragment.target] = vertex
                        }
                    }
                } else issues
                currentCoroutineContext().ensureActive()
                linked = LinkedStages(revision, peers)
                val timing = benchmark
                problems.update(reports, config, timing, revision) { revision == publications.value }
                if (timing != null && revision == publications.value) {
                    currentCoroutineContext().ensureActive()
                    timing(revision, "published")
                }
            }
        }
        scope.launch {
            changes.collectLatest { generation ->
                val batch = synchronized(pending) { pending.toSet() }
                val config = options
                if (batch.isEmpty() || config.validation == ValidationMode.OFF || project.isDisposed || !ProjectTrust.isTrusted(project)) {
                    return@collectLatest
                }
                delay(if (config.validation == ValidationMode.TYPING) config.delayMillis.milliseconds else 200.milliseconds)
                if (project.isDisposed) return@collectLatest
                discovery.start()
                val compiler = project.service<ShaderCompiler>()
                compiler.awaitDependencies()
                val plan = constrainedReadAction(
                    ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project),
                ) {
                    if (project.isDisposed) return@constrainedReadAction null
                    plan(batch, config)
                } ?: return@collectLatest
                currentCoroutineContext().ensureActive()
                val requests = synchronized(pending) {
                    if (generation != changes.value) return@collectLatest
                    pending.removeAll(batch)
                    for (check in plan.skipped) {
                        history.begin(check.target, check.variant, check.trigger, skipped = true)
                    }
                    plan.checks.mapNotNull {
                        history.begin(it.target, it.variant, it.trigger)
                    }.also { refreshDiagnostics() }
                }
                // collectLatest owns planning only. History cancels jobs whose inputs changed.
                for (request in requests) validate(compiler, request)
            }
        }
    }

    private fun plan(batch: Set<VirtualFile>, config: BuildOptions): AutomaticChecks {
        val manager = PsiManager.getInstance(project)
        val files = batch.associateWith { if (it.isValid) manager.findFile(it) else null }
        val plan = AutomaticChecks(config.validation)
        for (variant in config.automaticVariants()) {
            if (plan.full) break
            val affected = linkedMapOf<ShaderTarget, VirtualFile>()
            for ((file, psi) in files) {
                for (target in ShaderTargets.affected(project, file, psi, variant)) affected.putIfAbsent(target, file)
            }
            val (direct, dependent) = affected.keys.partition { it.file in batch }
            plan.add(variant, ShaderTargets.selection(project, direct + dependent, variant), affected)
        }
        return plan
    }

    private fun refreshOpenFiles() {
        scope.launch(Dispatchers.EDT) {
            if (project.isDisposed || !ProjectTrust.isTrusted(project)) return@launch
            val editors = FileEditorManager.getInstance(project)
            val files = (editors.selectedFiles.asList() + editors.openFiles).filter {
                it.isValid && it.isInLocalFileSystem && it.fileType === SlangFileType
            }
            synchronized(pending) {
                if (options.validation != ValidationMode.OFF && pending.addAll(files)) changes.value++
            }
        }
    }

    private fun validate(compiler: ShaderCompiler, request: ValidationRequest) {
        scope.launch {
            val job = currentCoroutineContext().job
            if (!synchronized(pending) { history.attach(request, job) }) return@launch
            try {
                val result = try {
                    compiler.compile(request.target, request.variant, validation = true, priority = CompilerPriority.VALIDATION)
                } catch (failure: IOException) {
                    LOG.debug("Automatic shader validation unavailable", failure)
                    null
                }
                currentCoroutineContext().ensureActive()
                if (project.isDisposed || !ProjectTrust.isTrusted(project)) return@launch
                synchronized(pending) {
                    if (history.finish(request, result)) refreshDiagnostics()
                }
            } finally {
                synchronized(pending) {
                    if (history.finish(request, null, cancelled = true)) refreshDiagnostics()
                }
            }
        }
    }

    fun coverage(file: VirtualFile? = null) = synchronized(pending) { history.coverage(file, options.active) }

    fun results(file: VirtualFile? = null) = synchronized(pending) { history.results(file) }

    fun evidenceReports(file: VirtualFile) = synchronized(pending) { history.evidenceReports(file) }

    fun beginExplicit(target: ShaderTarget, variant: ShaderVariant) = synchronized(pending) {
        discovery.start()
        history.begin(target, variant).also { refreshDiagnostics() }
    }

    fun skipExplicit(target: ShaderTarget, variant: ShaderVariant) {
        discovery.start()
        synchronized(pending) {
            history.begin(target, variant, null, skipped = true)
            refreshDiagnostics()
        }
    }

    fun finishExplicit(request: ValidationRequest, result: ShaderResult? = null, cancelled: Boolean = false) {
        if (project.isDisposed || !ProjectTrust.isTrusted(project)) return
        synchronized(pending) {
            if (history.finish(request, result, cancelled)) refreshDiagnostics()
        }
    }

    private fun consumers(file: VirtualFile) =
        project.getServiceIfCreated(ShaderCompiler::class.java)?.schedulingConsumers(file).orEmpty()

    private fun changed(file: VirtualFile, saved: Boolean, created: Boolean = false) {
        if (project.isDisposed || !file.isInLocalFileSystem) return
        val shadowed = if (created) consumers(file) else emptySet()
        if (created && shadowed.isEmpty()) return
        if (!created) {
            val source = file.isValid && file.fileType === SlangFileType && ProjectFileIndex.getInstance(project).isInContent(file)
            if (!source && !synchronized(pending) { history.tracks(file) } && consumers(file).isEmpty()) {
                synchronized(pending) { history.noteChange(file) }
                return
            }
        }
        if (!ProjectTrust.isTrusted(project)) return
        synchronized(pending) {
            if (history.invalidate(file)) refreshDiagnostics()
            for (source in shadowed) {
                if (history.invalidate(source)) refreshDiagnostics()
            }
            val mode = options.validation
            if (mode == ValidationMode.OFF) return
            if (saved || mode == ValidationMode.TYPING) {
                pending.add(file)
                changes.value++
            } else if (pending.remove(file)) {
                changes.value++
            }
        }
    }

    private fun reset() {
        synchronized(pending) {
            resetRevision++
            pending.clear()
            history.clear()
            changes.value++
            refreshDiagnostics()
        }
    }

    @Suppress("UnstableApiUsage") // The baseline SDK exposes project trust revocation through this topic.
    private fun watchFiles() {
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(TrustedProjectsListener.TOPIC, object : TrustedProjectsListener {
            override fun onProjectTrusted(project: Project) {
                if (project == this@ShaderValidation.project) scope.launch { restoreDependencies(project) }
            }

            override fun onProjectUntrusted(project: Project) {
                if (project == this@ShaderValidation.project) reset()
            }
        })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                documents.getFile(event.document)?.let { changed(it, saved = false) }
            }
        }, this)
        bus.subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun afterDocumentSaved(document: Document) {
                val file = documents.getFile(document) ?: return
                val mode = options.validation
                if (mode != ValidationMode.SAVE && mode != ValidationMode.SAVE_ALL &&
                    project.getServiceIfCreated(ShaderCompiler::class.java)?.preservedOnSave(file) == true
                ) return
                changed(file, saved = true)
            }

            override fun unsavedDocumentDropped(document: Document) {
                documents.getFile(document)?.let { changed(it, saved = true) }
            }

            override fun unsavedDocumentsDropped() = reset()
        })
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (project.isDisposed) return
                for (event in events) {
                    val file = (if (event is VFileCopyEvent) event.findCreatedFile() else event.file) ?: continue
                    if (event is VFileCreateEvent || event is VFileCopyEvent) {
                        if (!file.isDirectory) changed(file, saved = true, created = true)
                    } else if (event is VFileContentChangeEvent && !event.isFromSave ||
                        event is VFileDeleteEvent ||
                        event is VFileMoveEvent || event is VFilePropertyChangeEvent && event.isRename
                    ) {
                        changed(file, saved = true)
                    }
                }
            }
        })
    }

    @set:TestOnly
    @Volatile
    internal var benchmark: ((Long, String) -> Unit)? = null

    internal fun highlights(file: VirtualFile) = problems.highlights(file)

    internal fun diagnostics(file: VirtualFile) = highlights(file)?.diagnostics.orEmpty()

    internal fun variantErrors(file: VirtualFile) = highlights(file)?.errors.orEmpty()

    override fun dispose() {
        synchronized(pending) {
            pending.clear()
            history.clear()
            linked = LinkedStages(-1, emptyMap())
        }
        problems.dispose()
    }

    private companion object {
        val LOG = Logger.getInstance(ShaderValidation::class.java)
    }
}
