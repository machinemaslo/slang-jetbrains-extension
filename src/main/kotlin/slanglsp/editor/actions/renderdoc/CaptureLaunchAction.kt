package slanglsp.editor.actions.renderdoc

import com.intellij.execution.RunManager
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
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.execution.ParametersListUtil
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureStatus
import slanglsp.renderdoc.GpuPreferences
import slanglsp.renderdoc.RenderDocInstallation
import slanglsp.renderdoc.RenderDocOperation
import slanglsp.renderdoc.RenderDocRuntime
import slanglsp.renderdoc.RenderDocWorker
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
            else -> FileChooser.chooseFiles(FileChooserDescriptorFactory.singleFile(), project, null) { files ->
                val file = files.singleOrNull() ?: return@chooseFiles
                val configuration = RunManager.getInstance(project).selectedConfiguration?.name ?: file.name
                val args = Messages.showInputDialog(
                    project, message("gpu.arguments", configuration), message("action.Slang.RunCapture.text"), null,
                ) ?: return@chooseFiles
                session.start(file.toNioPath(), ParametersListUtil.parse(args), configuration)
            }
        }
    }
}

/** The selected IDE configuration is only a label. Launch a user-selected binary using RenderDoc's CLI. */
@Service(Service.Level.PROJECT)
internal class CaptureLaunch(private val project: Project, private val scope: CoroutineScope) {
    private data class Target(val ident: Int, val process: ProcessHandle)
    @Volatile
    private var target: Target? = null
    val active get() = target?.process?.isAlive == true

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

    fun next() = run { install ->
        val current = target?.takeIf { it.process.isAlive } ?: throw IOException()
        RenderDocWorker.request(install.host, RenderDocOperation.Control(current.ident, current.process.pid()))
    }

    fun start(file: Path, args: List<String>, configuration: String) = run { install ->
        val cli = install.renderdoccmd ?: throw IOException()
        if (!Files.isExecutable(file)) throw IOException()
        val root = Files.createDirectories(PathManager.getSystemDir().resolve("slang/renderdoc/runs"))
        val dir = Files.createTempDirectory(root, "run-")
        val registry = project.service<CaptureRegistry>()
        registry.associateLaunch(dir, configuration)
        val log = dir.resolve("launch.log")
        val command = listOf(cli.toString(), "capture", "-c", dir.resolve("frame").toString(), file.toString())
        val text = try {
            val process = ProcessBuilder(command + args).directory(file.parent.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(log.toFile()).start()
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
        val pid = RenderDocWorker.request(install.host, RenderDocOperation.Control(ident, 0))
        val handle = ProcessHandle.of(pid).orElseThrow { IOException() }
        target = Target(ident, handle)
        notify(message("gpu.launched", dir.toString()), NotificationType.INFORMATION)
        scope.launch {
            val watcher = launch {
                watchCaptures(setOf(dir), emptySet()) { path, revision ->
                    val key = path.toString()
                    if (revision != null && key !in registry.state.excluded && key !in registry.state.captures) {
                        registry.mark(key, CaptureStatus.DISCOVERED)
                        notify(message("gpu.capturedFile", key), NotificationType.INFORMATION)
                    }
                }
            }
            try {
                handle.onExit().await()
                // Allow the stable-write check to finish for a frame saved on exit.
                delay(7.seconds)
            } finally {
                watcher.cancel()
            }
        }
    }

    private fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("Slang LSP")
            .createNotification(message("gpu.title"), StringUtil.escapeXmlEntities(text), type).notify(project)
    }
}
