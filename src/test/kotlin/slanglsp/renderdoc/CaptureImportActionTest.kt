package slanglsp.renderdoc

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.FileDropEvent
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.runInEdtAndWait
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.actions.renderdoc.CaptureDropHandler
import slanglsp.editor.actions.renderdoc.CaptureConfiguration
import slanglsp.editor.actions.renderdoc.CaptureConfigurationType
import slanglsp.editor.actions.renderdoc.CaptureLaunch
import slanglsp.editor.actions.renderdoc.CaptureProcess
import slanglsp.gpu.capture.CaptureSession
import slanglsp.gpu.capture.SubmissionJournal

@Tag("gpu")
@Tag("renderdoc")
internal class CaptureImportActionTest {
    @Test
    fun independentSessionsCancelPendingWorkWhenAutomaticModeChanges(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("IndependentCaptures")
        runInEdtAndWait {
            fixture.setUp()
            TrustedProjects.setProjectTrusted(fixture.project, true)
        }
        try {
            val registry = fixture.project.service<CaptureRegistry>()
            val sessions = List(2) {
                CaptureSession(fixture.project, Files.createDirectory(temp.resolve("run-$it")), 1, null)
            }
            runBlocking(Dispatchers.IO) {
                val triggered = Channel<Int>(Channel.UNLIMITED)
                val jobs = sessions.flatMapIndexed { index, session ->
                    listOf(
                        launch { session.observePolicy() },
                        launch { session.requests { triggered.send(index) } },
                    )
                }
                try {
                    withTimeout(5.seconds) {
                        for (session in sessions) session.manual()
                        assertEquals(setOf(0, 1), setOf(triggered.receive(), triggered.receive()))
                        val old = sessions.map { checkNotNull(it.observation()) }
                        sessions.first().manual()
                        assertEquals(0, triggered.receive())
                        assertEquals(old.last(), sessions.last().observation())
                        val pending = sessions.map { checkNotNull(it.observation()) }
                        registry.preferences(discover = false, automatic = false, probable = false)
                        while (sessions.indices.any { sessions[it].observation() == pending[it] }) delay(10.milliseconds)
                        registry.preferences(discover = false, automatic = true, probable = false)
                        sessions.last().manual()
                        assertEquals(1, triggered.receive())
                        assertTrue(triggered.tryReceive().isFailure)
                    }
                } finally {
                    for (job in jobs) job.cancelAndJoin()
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    fun manualFrameDoesNotInheritFailedSignal(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ManualRecovery")
        runInEdtAndWait {
            fixture.setUp()
            TrustedProjects.setProjectTrusted(fixture.project, true)
        }
        try {
            val directory = temp.toRealPath()
            val session = CaptureSession(fixture.project, directory, 5, null)
            val registry = fixture.project.service<CaptureRegistry>()
            Files.writeString(directory.resolve("shader-reloaded"), "0".repeat(64))
            runBlocking(Dispatchers.IO) {
                val triggers = Channel<Unit>(Channel.UNLIMITED)
                val worker = launch {
                    session.requests(onFailure = { triggers.trySend(Unit) }, frameTimeout = 50.milliseconds) {
                        triggers.send(Unit)
                    }
                }
                try {
                    withTimeout(30.seconds) {
                        assertTrue(session.signaled())
                        triggers.receive()
                        val stale = checkNotNull(session.observation())
                        repeat(3) { triggers.receive() }
                        assertEquals(null, session.observation())
                        session.manual()
                        triggers.receive()
                        val manual = checkNotNull(session.observation())
                        assertTrue(stale != manual)
                        val path = Files.copy(Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE")), directory.resolve("manual.rdc"))
                        session.frame(captureRevision(path), stale)
                        session.frame(captureRevision(path), manual)
                        registry.changes.first { path.toString() in registry.state.captures }
                        assertEquals(CaptureStatus.READY.name, registry.state.statuses[path.toString()])
                    }
                } finally {
                    worker.cancelAndJoin()
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun missingFrameRetriesStopAndNewBuildCanProceed(@TempDir directory: Path) {
        val fixture = NativeServerSupport.isolatedFixture("MissingFrame")
        runInEdtAndWait { fixture.setUp() }
        try {
            val history = CaptureSession(fixture.project, directory, 5, null)
            val binary = directory.resolve("shader.spv")
            runBlocking(Dispatchers.IO) {
                val events = Channel<String>(Channel.UNLIMITED)
                val worker = launch {
                    history.requests({ events.trySend("failed") }, 25.milliseconds) { events.send("trigger") }
                }
                try {
                    withTimeout(5.seconds) {
                        history.built(setOf(Files.writeString(binary, "aaaa")))
                        repeat(3) { assertEquals("trigger", events.receive()) }
                        assertEquals("failed", events.receive())
                        history.built(setOf(Files.writeString(binary, "bbbb")))
                        assertEquals("trigger", events.receive())
                    }
                } finally {
                    worker.cancelAndJoin()
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun damagedObserverAndPriorSignalsDoNotDisableBuilds(@TempDir directory: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ReloadFallback")
        runInEdtAndWait { fixture.setUp() }
        try {
            val history = CaptureSession(fixture.project, directory, 5, 42)
            Files.writeString(directory.resolve("shader-submitted.42"), "truncated")
            Files.writeString(directory.resolve("shader-reloaded"), "a".repeat(64))
            val binary = directory.resolve("shader.SPV")
            runBlocking {
                val captures = Channel<Unit>(Channel.UNLIMITED)
                var triggers = 0
                val worker = launch {
                    history.requests(frameTimeout = null) {
                        if (++triggers == 1) throw java.io.IOException("Transient trigger failure")
                        captures.send(Unit)
                    }
                }
                try {
                    withTimeout(5.seconds) {
                        assertTrue(history.signaled())
                        captures.receive()
                        assertEquals(2, triggers)
                        assertTrue(history.signaled())
                        for (value in listOf("aaaa", "bbbb", "aaaa")) {
                            Files.writeString(binary, value)
                            history.built(setOf(binary))
                            history.built(setOf(binary))
                            captures.receive()
                        }
                        assertTrue(captures.tryReceive().isFailure)
                    }
                } finally {
                    worker.cancelAndJoin()
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_VKCUBE", matches = ".+")
    fun configuredRunQueuesAndImportsWithoutManualAnalysis() {
        val fixture = NativeServerSupport.isolatedFixture("ConfiguredCapture")
        runInEdtAndWait {
            fixture.setUp()
            TrustedProjects.setProjectTrusted(fixture.project, true)
        }
        try {
            val project = fixture.project
            val registry = project.service<CaptureRegistry>()
            val type = ConfigurationTypeUtil.findConfigurationType(CaptureConfigurationType::class.java)
            val profile = type.configurationFactories.single().createTemplateConfiguration(project) as CaptureConfiguration
            val options = profile.settings
            options.executable = System.getenv("SLANG_RENDERDOC_VKCUBE")
            options.arguments = "--c 6000 --width 128 --height 128"
            assertEquals(-1, options.frame)
            assertTrue(options.onReload)
            options.history = 1
            profile.checkConfiguration()
            assertTrue(options.analyze)
            val process = profile.start()
            process.startNotify()
            try {
                runBlocking {
                    withTimeout(30.seconds) {
                        while (registry.state.captures.isEmpty()) delay(50.milliseconds)
                    }
                }
                val path = registry.state.captures.keys.single()
                val directory = Path.of(path).parent
                assertEquals(CaptureStatus.READY.name, registry.state.statuses[path])
                assertEquals(profile.name, registry.state.launches[directory.toString()])
                val capture = project.awaitCapture(path).versions.capture
                assertEquals("Vulkan", capture.header.api)
                if (!System.getenv("SLANG_VULKAN_OBSERVER").isNullOrBlank() ||
                    CaptureLaunch::class.java.getResource("/renderdoc/observer/x64-linux/libslang_observer.so") != null
                ) {
                    val journal = Files.newDirectoryStream(directory, "shader-submitted.*").use { it.single() }
                    val pid = journal.fileName.toString().substringAfterLast('.').toLong()
                    val reader = SubmissionJournal(directory, pid)
                    val submitted = checkNotNull(reader.drain()).flatten().toSet()
                    assertEquals(capture.analysis.events.flatMap { it.shaders }.map {
                        capture.analysis.shaders.getValue(it).binary
                    }.toSet(), submitted)
                }
                val signal = directory.resolve("shader-reloaded")
                Files.writeString(signal, "0".repeat(64))
                runBlocking {
                    withTimeout(30.seconds) {
                        while (CaptureStatus.STALE !in registry.status.values) delay(50.milliseconds)
                    }
                }
                assertEquals(setOf(path), registry.state.captures.keys)
                Files.writeString(signal, capture.analysis.shaders.values.first().binary)
                runBlocking {
                    withTimeout(30.seconds) {
                        while (path in registry.state.captures || Files.exists(Path.of(path))) delay(50.milliseconds)
                    }
                }
                val next = registry.state.captures.keys.single()
                assertTrue(checkNotNull(project.awaitCapture(next).versions.capture.frameNumber) > checkNotNull(capture.frameNumber))
            } finally {
                if (!process.isProcessTerminated) process.destroyProcess()
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_VKCUBE", matches = ".+")
    fun launchesAndRequestsOneFrame() {
        val fixture = NativeServerSupport.isolatedFixture("CaptureLaunch")
        val process = CaptureProcess()
        runInEdtAndWait {
            fixture.setUp()
            TrustedProjects.setProjectTrusted(fixture.project, true)
        }
        try {
            val project = fixture.project
            val registry = project.service<CaptureRegistry>()
            val launch = project.service<CaptureLaunch>()
            val executable = Path.of(System.getenv("SLANG_RENDERDOC_VKCUBE"))
            // The process handler stops the cube after capture. A frame limit can expire
            // before the controller connects, especially on an unthrottled Xvfb display.
            val args = buildList {
                addAll(listOf("--width", "128", "--height", "128"))
                if (!System.getenv("WAYLAND_DISPLAY").isNullOrBlank()) {
                    addAll(listOf("--present_mode", "0"))
                }
            }
            runBlocking {
                withTimeout(30.seconds) {
                    launch.start(executable, args, "Vulkan cube", handler = process)
                    process.startNotify()
                    while (!launch.active) delay(50.milliseconds)
                    launch.next()
                    val directory = Path.of(registry.state.launches.entries.single { it.value == "Vulkan cube" }.key)
                    while (registry.status.keys.none { Path.of(it).parent == directory }) delay(50.milliseconds)
                    val path = registry.status.keys.single { Path.of(it).parent == directory }
                    assertEquals(CaptureStatus.DISCOVERED, registry.status[path])
                    assertFalse(path in registry.state.captures)
                    assertEquals("Vulkan", RenderDocRuntime().header(Path.of(path)).api)
                }
            }
        } finally {
            if (!process.isProcessTerminated) process.destroyProcess()
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    fun importsSelectionAndDropIntoWorkspace(@TempDir temp: Path) {
        val source = Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE"))
        val first = Files.copy(source, temp.resolve("first.rdc"))
        val second = Files.copy(source, temp.resolve("second.RDC"))
        val third = Files.copy(source, temp.resolve("third.rdc"))
        val fixture = NativeServerSupport.isolatedFixture("CaptureImport")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val registry = project.service<CaptureRegistry>()
            runInEdtAndWait {
                TrustedProjects.setProjectTrusted(project, true)
                val selection = listOf(first, second).map {
                    checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it))
                }
                val context = SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.VIRTUAL_FILE_ARRAY, selection.toTypedArray())
                    .build()
                val action = checkNotNull(ActionManager.getInstance().getAction("Slang.ImportCapture"))
                val event = AnActionEvent.createEvent(
                    action, context, null, ActionPlaces.PROJECT_VIEW_POPUP, ActionUiKind.POPUP, null,
                )
                ActionUtil.updateAction(action, event)
                assertTrue(event.presentation.isEnabledAndVisible)
                assertFalse(ActionUtil.performAction(action, event).isIgnored)
            }
            runBlocking {
                val handler = CaptureDropHandler()
                fun drop(vararg paths: Path) =
                    FileDropEvent(project, StringSelection(""), paths.map { it.toFile() }, null)
                assertFalse(handler.handleDrop(drop(third, temp.resolve("shader.slang"))))
                assertTrue(handler.handleDrop(drop(third)))
                withTimeout(30.seconds) {
                    while (registry.state.captures.size < 3) delay(20.milliseconds)
                }
            }
            val digest = captureRevision(first).sha256()
            assertEquals(
                listOf(first, second, third).associate { it.toRealPath().toString() to digest },
                registry.state.captures,
            )
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
