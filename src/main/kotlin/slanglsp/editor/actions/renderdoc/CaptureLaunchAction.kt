package slanglsp.editor.actions.renderdoc

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.NopProcessHandler
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.EnvironmentUtil
import com.intellij.util.execution.ParametersListUtil
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.capture.CaptureSession
import slanglsp.gpu.capture.SUBMISSION_FILE
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureRevision
import slanglsp.renderdoc.CaptureStatus
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.GpuPreferences
import slanglsp.renderdoc.RenderDocInstallation
import slanglsp.renderdoc.RenderDocOperation
import slanglsp.renderdoc.RenderDocRuntime
import slanglsp.renderdoc.RenderDocWorker
import slanglsp.renderdoc.shaderConfiguration
import slanglsp.renderdoc.watchCaptures

internal class CaptureLaunchAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        event.presentation.isEnabled = project != null && ProjectTrust.isTrusted(project) &&
            (event.actionManager.getId(this) != "Slang.NextFrame" || project.service<CaptureLaunch>().active)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        if (!ProjectTrust.isTrusted(project)) return
        val session = project.service<CaptureLaunch>()
        when (event.actionManager.getId(this)) {
            "Slang.NextFrame" -> session.next()
            "Slang.OpenCapture" -> FileChooser.chooseFiles(
                FileChooserDescriptorFactory.singleFile().withExtensionFilter("rdc"), project, null,
            ) { files -> files.singleOrNull()?.let { session.open(it.toNioPath()) } }
            else -> {
                val selected = RunManager.getInstance(project).selectedConfiguration
                if (selected?.configuration is CaptureConfiguration) {
                    ProgramRunnerUtil.executeConfiguration(selected, DefaultRunExecutor.getRunExecutorInstance())
                    return
                }
                chooseApplication(project, session, selected?.name)
            }
        }
    }

    private fun chooseApplication(project: Project, session: CaptureLaunch, selected: String?) {
        FileChooser.chooseFiles(FileChooserDescriptorFactory.singleFile(), project, null) { files ->
            val file = files.singleOrNull() ?: return@chooseFiles
            val configuration = selected ?: file.name
            val args = Messages.showInputDialog(
                project, message("gpu.arguments", configuration), message("action.Slang.RunCapture.text"), null,
            ) ?: return@chooseFiles
            session.start(file.toNioPath(), ParametersListUtil.parse(args), configuration,
                frame = -1, analyze = true, onReload = true)
        }
    }
}

internal class CaptureProcess : NopProcessHandler() {
    @Volatile
    private var application: ProcessHandle? = null

    fun attach(handle: ProcessHandle) {
        application = handle
        if (isProcessTerminating || isProcessTerminated) handle.destroy()
    }

    fun finished(code: Int) = notifyProcessTerminated(code)

    override fun destroyProcessImpl() {
        application?.destroy()
        super.destroyProcessImpl()
    }
}

@Service(Service.Level.PROJECT)
internal class CaptureLaunch(private val project: Project, private val scope: CoroutineScope) {
    private data class Target(val ident: Int, val process: ProcessHandle)
    private val runs = ConcurrentHashMap<Target, suspend () -> Unit>()
    private fun singleRun() = runs.entries.singleOrNull { it.key.process.isAlive }
    val active get() = singleRun() != null

    private fun run(action: (RenderDocInstallation) -> Unit) {
        scope.launch(Dispatchers.IO) {
            if (!ProjectTrust.isTrusted(project)) return@launch
            try {
                val install = service<RenderDocRuntime>().installation(service<GpuPreferences>().state.settings())
                runInterruptible { action(install) }
            } catch (_: IOException) {
                notify(message("gpu.launchFailed"), NotificationType.WARNING)
            }
        }
    }

    fun open(file: Path) = run { install ->
        val gui = install.qrenderdoc ?: throw IOException()
        ProcessBuilder(gui.toString(), file.toString()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    }

    fun next() {
        val run = singleRun()?.value ?: return
        scope.launch(Dispatchers.IO) {
            try {
                if (ProjectTrust.isTrusted(project)) run()
            } catch (_: IOException) {
                notify(message("gpu.launchFailed"), NotificationType.WARNING)
            }
        }
    }

    private fun trigger(install: RenderDocInstallation, current: Target) {
        RenderDocWorker.request(install.host, RenderDocOperation.Control(current.ident, current.process.pid()))
    }

    private fun captureReady(
        registry: CaptureRegistry, path: Path, revision: CaptureRevision, analyze: Boolean,
    ) {
        val key = path.toString()
        fun allowed() = ProjectTrust.isTrusted(project) && key !in registry.state.excluded && key !in registry.state.disabled
        if (revision.path != key || !allowed()) return
        if (!analyze || !registry.state.automatic) {
            if (key !in registry.state.captures) {
                registry.mark(key, CaptureStatus.DISCOVERED)
                notify(message("gpu.capturedFile", key), NotificationType.INFORMATION)
            }
            return
        }
        // Large imports can outlive the process and its directory watcher.
        scope.launch(Dispatchers.IO) {
            try {
                val settings = project.shaderConfiguration()
                if (!allowed() || !registry.state.automatic) return@launch
                registry.importCapture(path, settings, discovered = revision)
            } catch (error: RenderDocException) {
                project.service<CaptureImportTasks>().reportFailure(revision, error)
            } catch (_: IOException) {
                notify(message("gpu.run.importFailed", key), NotificationType.WARNING)
            }
        }
    }

    private suspend fun reload(install: RenderDocInstallation, current: Target) {
        if (!current.process.isAlive || !ProjectTrust.isTrusted(project)) return
        runInterruptible { trigger(install, current) }
    }

    fun start(
        file: Path,
        args: List<String>,
        configuration: String,
        directory: Path = file.parent,
        frame: Int = 0,
        analyze: Boolean = false,
        handler: CaptureProcess? = null,
        onReload: Boolean = false,
        history: Int = 5,
    ) {
        scope.launch(Dispatchers.IO) {
            try {
                if (!ProjectTrust.isTrusted(project) || handler?.isProcessTerminated == true) throw IOException()
                val install = service<RenderDocRuntime>().installation(service<GpuPreferences>().state.settings())
                val dir = Files.createTempDirectory(
                    Files.createDirectories(PathManager.getSystemDir().resolve("slang/renderdoc/runs")), "run-",
                ).toRealPath()
                val registry = project.service<CaptureRegistry>()
                registry.associateLaunch(dir, configuration)
                val current = runInterruptible { launchTarget(install, dir, file, args, directory, frame, onReload) }
                if (current != null) {
                    handler?.attach(current.process)
                    if (handler == null) notify(message("gpu.launched", dir.toString()), NotificationType.INFORMATION)
                }
                val captures = if (onReload) CaptureSession(project, dir, history, current?.process?.pid()) else null
                val session = captures?.let {
                    launch {
                        it.requests(
                            onFailure = { notify(message("gpu.launchFailed"), NotificationType.WARNING) },
                            onMismatch = { notify(message("gpu.run.mismatch"), NotificationType.WARNING) },
                            frameTimeout = if (analyze) 20.seconds else null,
                        ) {
                            if (current != null && registry.state.automatic) reload(install, current)
                        }
                    }
                }
                val signal: (suspend () -> Unit)? = if (captures != null && current != null) {
                    {
                        if (!captures.signaled()) notify(message("gpu.run.mismatch"), NotificationType.WARNING)
                    }
                } else null
                // Registration includes an initial scan for captures completed before target control connected.
                val watcher = launch {
                    if (captures != null) launch { captures.observePolicy() }
                    if (analyze && captures != null && current != null) {
                        launch { captures.observeSources() }
                    }
                    val roots = if (signal == null || !analyze) emptySet() else setOf(file.parent, directory)
                    val outputs = roots.flatMapTo(hashSetOf()) { listOf(it, it.resolve("shaders"), it.resolve("Shaders")) }
                    watchCaptures(setOf(dir), emptySet(), signal, outputs, { files ->
                        if (current != null && registry.state.automatic && ProjectTrust.isTrusted(project)) {
                            captures?.built(files)
                        }
                    }, observe = { path ->
                        val ticket = captures?.observation()
                        val policy = registry.policyRevision.value
                        val deliver: suspend (CaptureRevision?) -> Unit = { revision ->
                            if (revision != null && revision.path == path.toString() && policy == registry.policyRevision.value) {
                                if (captures != null && analyze && registry.state.automatic) {
                                    if (ticket != null) captures.frame(revision, ticket)
                                } else captureReady(registry, path, revision, analyze)
                            }
                        }
                        deliver
                    })
                }
                try {
                    if (current != null) runs[current] = {
                        if (captures != null && analyze && registry.state.automatic) captures.manual()
                        else reload(install, current)
                    }
                    current?.process?.onExit()?.await()
                    handler?.finished(0)
                } finally {
                    if (current != null) runs.remove(current)
                    // Let the last stable-write check finish, including apps that exit after a single frame.
                    delay(7.seconds)
                    watcher.cancelAndJoin()
                    if (session?.isActive == true) captures.finish()
                }
            } catch (_: IOException) {
                handler?.finished(1)
                notify(message("gpu.launchFailed"), NotificationType.WARNING)
            }
        }
    }

    private fun launchTarget(
        install: RenderDocInstallation, dir: Path, file: Path, args: List<String>, directory: Path, frame: Int,
        onReload: Boolean,
    ): Target? {
        val cli = install.renderdoccmd ?: throw IOException()
        if (!Files.isExecutable(file)) throw IOException()
        val log = dir.resolve("launch.log")
        val command = listOf(cli.toString(), "capture", "-c", dir.resolve("frame").toString(), file.toString())
        val text = try {
            val builder = ProcessBuilder(command + args).directory(directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(log.toFile())
            if (onReload) {
                builder.environment()["SLANG_RENDERDOC_RELOADED"] = dir.resolve("shader-reloaded").toString()
                configureObserver(builder, dir)
            }
            val process = builder.start()
            try {
                if (!process.waitFor(15, TimeUnit.SECONDS)) throw IOException()
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            Files.newInputStream(log).use { it.readNBytes(8192).decodeToString() }
        } finally {
            // Windows can keep the inherited handle open for the life of the target.
            try {
                Files.deleteIfExists(log)
            } catch (_: IOException) {
                log.toFile().deleteOnExit()
            }
        }
        val ident = Regex("""Launched as ID (\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw IOException()
        return try {
            val pid = RenderDocWorker.request(install.host, RenderDocOperation.Control(ident, 0, frame))
            Target(ident, ProcessHandle.of(pid).orElseThrow { IOException() })
        } catch (failure: IOException) {
            if (Files.newDirectoryStream(dir, "*.rdc").use { it.iterator().hasNext() }) null else throw failure
        }
    }

    // Only use the plugin's own native resources or the developer's explicit environment override.
    private fun bundledObserver(dir: Path): Path? {
        val prefix = "/renderdoc/observer/x64-linux"
        val loader = CaptureLaunch::class.java
        val manifest = "VkLayer_slang_observer.json"
        val library = "libslang_observer.so"
        val json = loader.getResource("$prefix/$manifest") ?: return null
        val binary = loader.getResource("$prefix/$library") ?: return null
        return try {
            val root = Files.createDirectory(dir.resolve("observer"))
            binary.openStream().use { Files.copy(it, root.resolve(library)) }
            json.openStream().use { Files.copy(it, root.resolve(manifest)) }
            root
        } catch (_: IOException) {
            null
        }
    }

    private fun configureObserver(builder: ProcessBuilder, dir: Path) {
        if (!SystemInfo.isLinux || System.getProperty("os.arch") !in setOf("amd64", "x86_64")) return
        val location = EnvironmentUtil.getValue("SLANG_VULKAN_OBSERVER")
        val root = if (location == null) bundledObserver(dir) ?: return else Path.of(location)
        if (!root.isAbsolute || !Files.isRegularFile(root.resolve("VkLayer_slang_observer.json"))) return
        val environment = builder.environment()
        // Observe application bytes above RenderDoc. An explicit layer also sees its overlay shaders.
        val key = "VK_ADD_IMPLICIT_LAYER_PATH"
        environment[key] = listOfNotNull(root.toString(), environment[key]?.takeIf(String::isNotBlank))
            .joinToString(java.io.File.pathSeparator)
        environment["SLANG_OBSERVE_VULKAN"] = "1"
        environment["SLANG_RENDERDOC_SUBMITTED"] = dir.resolve(SUBMISSION_FILE).toString()
    }

    private fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("Slang LSP")
            .createNotification(message("gpu.title"), StringUtil.escapeXmlEntities(text), type).notify(project)
    }
}
