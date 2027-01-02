package slanglsp.build.ui

import com.intellij.build.BuildProgressListener
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.EventResult
import com.intellij.build.events.FailureResult
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.FinishEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.ProgressBuildEvent
import com.intellij.build.events.SkippedResult
import com.intellij.build.events.StartBuildEvent
import com.intellij.build.events.StartEvent
import com.intellij.build.events.SuccessResult
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SkippedResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.build.process.BuildProcessHandler
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.reportSequentialProgress
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.TargetSelection
import slanglsp.build.validation.ShaderValidation

@Service(Service.Level.PROJECT)
internal class ShaderBuilds(private val project: Project, private val scope: CoroutineScope) {
    fun start(file: VirtualFile, entry: SelectedEntry? = null, variant: ShaderVariant? = null, currentOnly: Boolean = false) {
        val selected = variant ?: project.service<ShaderBuildSettings>().options.active
        start(ShaderBuildRequest(file, entry, listOf(selected), currentOnly))
    }

    fun validateAll(file: VirtualFile, entry: SelectedEntry? = null) {
        val variants = project.service<ShaderBuildSettings>().options.variants
        start(ShaderBuildRequest(file, entry, variants, validation = true))
    }

    fun start(request: ShaderBuildRequest) {
        if (!ProjectTrust.isTrusted(project)) return
        scope.launch {
            withBackgroundProgress(project, request.progress) {
                ShaderBuild(project, project.service<BuildViewManager>()).run(request) { target, selected ->
                    project.service<ShaderCompiler>().compile(target, selected, validation = request.validation)
                }
            }
        }
    }
}

internal class ShaderBuild(private val project: Project, private val listener: BuildProgressListener) {
    private val id = Any()
    private var incomplete = false
    private var skippedOutput = false
    private var frontendOnly = false
    private var snapshot: ValidationSnapshot? = null

    suspend fun run(
        file: VirtualFile,
        entry: SelectedEntry?,
        variant: ShaderVariant,
        compile: suspend (ShaderTarget, ShaderVariant) -> ShaderResult,
    ) = run(ShaderBuildRequest(file, entry, listOf(variant)), compile)

    suspend fun run(
        request: ShaderBuildRequest,
        compile: suspend (ShaderTarget, ShaderVariant) -> ShaderResult,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!ProjectTrust.isTrusted(project)) return false
        val title = if (request.validation) request.progress else message("build.ui.title", request.variants.single().name)
        val process = CompilationProcess(title, currentCoroutineContext().job)
        val workingDir = project.basePath ?: request.file.parent?.path.orEmpty()
        val restart = RerunShaders(request)
        val retry = RerunShaders(request, failedOnly = true)
        val failed = mutableListOf<ShaderVariant>()
        val descriptor = DefaultBuildDescriptor(id, title, workingDir, System.currentTimeMillis())
            .withProcessHandler(process, null)
        descriptor.installReruns(restart, retry.takeIf { request.validation })
        descriptor.isActivateToolWindowWhenAdded = true
        process.startNotify()
        send(StartBuildEvent.builder(request.progress, descriptor).build())
        return report(id, { result ->
            restart.variants = request.variants
            retry.variants = failed.toList()
            val summary = if (request.validation) when (result) {
                is SkippedResult -> message("build.ui.validate.canceled")
                is FailureResult -> if (incomplete) message("build.ui.validate.incomplete") else message("build.ui.validate.failed")
                else -> if (skippedOutput) message("build.ui.validate.partial") else message("build.ui.validate.success")
            } else when (result) {
                is SkippedResult -> message("build.ui.canceled")
                is FailureResult -> message("build.ui.failed")
                else -> if (frontendOnly) message("build.ui.frontend") else message("build.ui.success")
            }
            process.finish(result)
            send(FinishBuildEvent.builder(id, summary, result).build())
        }) {
            if (request.entry == null && !request.currentOnly) {
                project.service<ShaderCompiler>().awaitDependencies()
                currentCoroutineContext().ensureActive()
                if (!ProjectTrust.isTrusted(project)) {
                    error(id, message("build.trust.required"))
                    return@report false
                }
            }
            if (!request.validation) {
                return@report runVariant(id, request, request.variants.single(), compile) == true
            }
            val batch = constrainedReadAction(ReadConstraint.withDocumentsCommitted(project)) {
                ValidationSnapshot(project)
            }
            snapshot = batch
            reportSequentialProgress(request.variants.size) { reporter ->
                for (variant in request.variants) {
                    currentCoroutineContext().ensureActive()
                    if (!batch.current()) break
                    val group = Any()
                    val label = variant.displayName()
                    send(StartEvent.builder(group, label).withParentId(id).build())
                    output(id, label)
                    var skipped = false
                    val success = report(group, { result ->
                        val status = if (skipped) SkippedResultImpl() else result
                        send(FinishEvent.builder(group, label, status).withParentId(id).build())
                    }) {
                        reporter.itemStep(label) {
                            val outcome = runVariant(group, request, variant, compile)
                            skipped = outcome == null
                            outcome != false
                        }
                    }
                    if (!success) failed.add(variant)
                }
            }
            if (!batch.current()) error(id, message("build.ui.changed"))
            if (!batch.complete()) incomplete = true
            !incomplete && failed.isEmpty()
        }
    }

    private suspend fun runVariant(
        parent: Any,
        request: ShaderBuildRequest,
        variant: ShaderVariant,
        compile: suspend (ShaderTarget, ShaderVariant) -> ShaderResult,
    ): Boolean? {
        val changes = project.service<ProjectSlangChanges>()
        var revision = changes.projectRevision()
        val selection = request.resolve(project, variant)
        currentCoroutineContext().ensureActive()
        if (selection == null) {
            error(parent, message("build.ui.changed"))
            return false
        }
        val targets = selection.builds
        for (target in selection.unresolved) {
            currentCoroutineContext().ensureActive()
            project.service<ShaderValidation>().skipExplicit(target, variant)
            incomplete = true
            val text = message("build.ui.validate.unresolved", target.label())
            send(MessageEvent.builder(text, MessageEvent.Kind.WARNING).withParentId(parent)
                .withFilePosition(FilePosition(target.file.toNioPath(), -1, -1)).build())
            output(id, text)
        }
        if (targets.isEmpty()) {
            if (selection.unresolved.isNotEmpty()) return false
            val text = message("build.ui.empty")
            send(MessageEvent.builder(text, MessageEvent.Kind.INFO).withParentId(parent).withDescription(text).build())
            output(id, text)
            return null
        }
        return reportSequentialProgress(targets.size) { reporter ->
            var success = selection.unresolved.isEmpty()
            for ((index, target) in targets.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (snapshot?.current() == false) return@reportSequentialProgress false
                if (!ProjectTrust.isTrusted(project)) {
                    error(parent, message("build.trust.required"))
                    return@reportSequentialProgress false
                }
                // Recheck queued stages when the project changes during compilation.
                val current = changes.projectRevision()
                if (!request.available(project, variant) || !target.file.isValid ||
                    current != revision && !selection.matches(request.resolve(project, variant))
                ) {
                    error(parent, message("build.ui.changed"))
                    return@reportSequentialProgress false
                }
                revision = current
                val label = target.label()
                val compiled = reporter.itemStep(label) {
                    compileShader(parent, label) { trackedCompile(target, variant, compile) }
                }
                if (!compiled) success = false
                send(ProgressBuildEvent.builder(parent, label).withTotal(targets.size.toLong()).withProgress(index + 1L).build())
            }
            success
        }
    }

    private fun ShaderTarget.label() = message("build.ui.shader", file.name, entry, stage)

    private fun TargetSelection.matches(other: TargetSelection?) =
        other != null && builds == other.builds && unresolved == other.unresolved

    private suspend fun trackedCompile(
        target: ShaderTarget,
        variant: ShaderVariant,
        compile: suspend (ShaderTarget, ShaderVariant) -> ShaderResult,
    ): ShaderResult {
        val validation = project.service<ShaderValidation>()
        val request = validation.beginExplicit(target, variant)
        snapshot?.track(request)
        var result: ShaderResult? = null
        try {
            val compiled = compile(target, variant)
            currentCoroutineContext().ensureActive()
            result = compiled
            return compiled
        } finally {
            validation.finishExplicit(request, result, cancelled = currentCoroutineContext().job.isCancelled)
        }
    }

    private suspend fun compileShader(parent: Any, @Nls label: String, compile: suspend () -> ShaderResult): Boolean {
        val child = Any()
        send(StartEvent.builder(child, label).withParentId(parent).build())
        return report(child, { result ->
            send(FinishEvent.builder(child, label, result).withParentId(parent).build())
        }) {
            output(id, label)
            val validation = project.service<ShaderValidation>()
            val resetRevision = validation.resetRevision
            val result = try {
                compile()
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                incomplete = true
                error(child, message("build.ui.setup", failure.localizedMessage ?: failure.javaClass.simpleName))
                return@report false
            }
            currentCoroutineContext().ensureActive()
            if (snapshot?.current() == false) return@report false
            if (resetRevision != validation.resetRevision) {
                error(child, message("build.ui.changed"))
                return@report false
            }
            publish(child, result)
            if (result.unavailable) incomplete = true
            result.success
        }
    }

    private suspend fun publish(child: Any, result: ShaderResult) {
        if (result.log.isNotBlank()) {
            output(id, result.log)
            output(child, result.log)
        }
        if (result.checkSkipped) {
            skippedOutput = true
            if (result.frontendOnly) frontendOnly = true
            send(MessageEvent.builder(result.checkSummary, MessageEvent.Kind.INFO).withParentId(child).build())
        }
        val published = mutableSetOf<ShaderDiagnostic>()
        for (diagnostic in result.diagnostics) publishDiagnostic(child, diagnostic, published)
        if (!result.success && result.diagnostics.none { it.error }) {
            error(child, result.log.lineSequence().firstOrNull { it.isNotBlank() } ?: message("build.ui.failed"))
        }
        val path = result.output ?: return
        withContext(Dispatchers.IO) {
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        }
        val text = message("build.ui.output", path)
        output(id, text)
        send(MessageEvent.builder(text, MessageEvent.Kind.INFO).withParentId(child)
            .withFilePosition(FilePosition(path, -1, -1)).build())
    }

    private suspend fun publishDiagnostic(child: Any, diagnostic: ShaderDiagnostic, published: MutableSet<ShaderDiagnostic>) {
        currentCoroutineContext().ensureActive()
        if (!published.add(diagnostic)) return
        val kind = when {
            diagnostic.error -> MessageEvent.Kind.ERROR
            diagnostic.severity == HighlightSeverity.WARNING -> MessageEvent.Kind.WARNING
            else -> MessageEvent.Kind.INFO
        }
        val text = diagnostic.code?.let { "[$it] ${diagnostic.message}" } ?: diagnostic.message
        val event = MessageEvent.builder(text, kind).withParentId(child)
        val file = diagnostic.file
        if (file != null && file.isValid && file.isInLocalFileSystem) {
            val endLine = diagnostic.endLine
            val endColumn = diagnostic.endColumn
            val line = diagnostic.line - 1
            val column = diagnostic.column - 1
            val position = if (endLine != null && endColumn != null && endColumn > 0 &&
                (endLine > diagnostic.line || endLine == diagnostic.line && endColumn > diagnostic.column)
            ) {
                FilePosition(file.toNioPath(), line, column, endLine - 1, endColumn - 1)
            } else FilePosition(file.toNioPath(), line, column)
            send(event.withFilePosition(position).build())
        } else {
            send(event.withDescription(text).build())
        }
        for (note in diagnostic.notes) publishDiagnostic(child, note, published)
    }

    private fun error(parent: Any, @Nls text: String) {
        send(MessageEvent.builder(text, MessageEvent.Kind.ERROR).withParentId(parent).withDescription(text).build())
        output(id, text)
        if (parent !== id) output(parent, text)
    }

    private var failureReported = false

    private suspend fun report(parent: Any, finish: (EventResult) -> Unit, action: suspend () -> Boolean) =
        reportResult(finish) {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportFailure(parent, failure)
                throw failure
            } catch (failure: LinkageError) {
                reportFailure(parent, failure)
                throw failure
            }
        }

    private fun reportFailure(parent: Any, failure: Throwable) {
        if (failureReported) return
        failureReported = true
        val cause = generateSequence(failure) { it.cause }.take(16).last()
        error(parent, message("build.ui.setup", cause.toString().lineSequence().first()))
    }

    private fun output(parent: Any, @Nls text: String) {
        send(OutputBuildEvent.builder(text.trimEnd() + "\n").withParentId(parent).build())
    }

    private fun send(event: BuildEvent) = listener.onEvent(id, event)
}

// The 262 SDK exposes Build toolbar contributions only through these experimental methods.
@Suppress("UnstableApiUsage")
private fun DefaultBuildDescriptor.installReruns(restart: RerunShaders, retry: RerunShaders?) {
    withRestartAction(restart)
    if (retry != null) withAction(retry)
}

/** Always close the active shader and its parent build, including cancellation from either IDE progress surface. */
private suspend fun reportResult(finish: (EventResult) -> Unit, action: suspend () -> Boolean): Boolean {
    var result: EventResult = FailureResultImpl()
    try {
        val success = action()
        currentCoroutineContext().ensureActive()
        if (success) result = SuccessResultImpl()
        return success
    } catch (canceled: CancellationException) {
        result = SkippedResultImpl()
        throw canceled
    } finally {
        finish(result)
    }
}

private class CompilationProcess(private val title: String, private val job: Job) : BuildProcessHandler() {
    override fun getExecutionName() = title
    override fun getProcessInput() = null
    override fun detachIsDefault() = false
    override fun detachProcessImpl() = notifyProcessDetached()
    override fun destroyProcessImpl() = job.cancel()

    fun finish(result: EventResult) {
        notifyProcessTerminated(if (result is SuccessResult) 0 else 1)
    }
}
