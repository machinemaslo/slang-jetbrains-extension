package slanglsp.renderdoc

import com.intellij.ide.trustedProjects.TrustedProjects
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
import kotlinx.coroutines.delay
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
import slanglsp.editor.actions.renderdoc.CaptureLaunch

@Tag("gpu")
@Tag("renderdoc")
internal class CaptureImportActionTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_VKCUBE", matches = ".+")
    fun launchesAndRequestsOneFrame() {
        val fixture = NativeServerSupport.isolatedFixture("CaptureLaunch")
        runInEdtAndWait {
            fixture.setUp()
            TrustedProjects.setProjectTrusted(fixture.project, true)
        }
        try {
            val project = fixture.project
            val registry = project.service<CaptureRegistry>()
            val launch = project.service<CaptureLaunch>()
            val executable = Path.of(System.getenv("SLANG_RENDERDOC_VKCUBE"))
            val args = listOf("--c", "600", "--width", "128", "--height", "128")
            runBlocking {
                withTimeout(30.seconds) {
                    launch.start(executable, args, "Vulkan cube")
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
