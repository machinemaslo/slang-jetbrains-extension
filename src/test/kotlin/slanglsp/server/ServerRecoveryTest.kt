package slanglsp.server

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.StatusBar
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.BalloonLayout
import java.awt.Rectangle
import java.io.IOException
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import slanglsp.SlangBundle.message
import slanglsp.TestDependencies
import slanglsp.discovery.ExecutableLocator.slangdName
import slanglsp.editor.NativeServerSupport
import slanglsp.server.ServerConnection.findExecutable
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.settings.project.ProjectSettings

internal class ServerRecoveryTest {
    internal enum class Trigger {
        ACTIVATION,
        VFS
    }

    @ParameterizedTest
    @EnumSource(Trigger::class)
    @Throws(Exception::class)
    fun startsAfterMissingExecutableWithoutRestartingTheIde(trigger: Trigger, @TempDir temporary: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ServerRecovery")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val settings = ProjectSettings.getInstance(project)
            val original = settings.getState()
            val state = settings.getState()
            state.useLocalVcpkgSlangd = false
            state.explicitSlangdLocation = ""
            settings.loadState(state)
            try {
                Assumptions.assumeTrue(
                    findExecutable(project) == null, "Requires no unrelated slangd on PATH or in Vulkan SDK")
                val recovery = project.getService(ServerRecovery::class.java)
                var shownMessage: String? = null
                runInEdtAndWait {
                    TestDialogManager.setTestDialog({ message ->
                        shownMessage = message
                        Messages.CANCEL
                    }, fixture.testRootDisposable)
                    TrustedProjects.setProjectTrusted(project, true)
                    ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                    val file = fixture.addFileToProject("recover.slang", "float value = 0;\n")
                    FileEditorManager.getInstance(project).openFile(file.virtualFile, true)
                }
                runInEdtAndWait {
                    PlatformTestUtil.waitWithEventsDispatching(
                        "missing slangd message is shown",
                        { shownMessage != null },
                        15)
                    Assertions.assertEquals(message("server.missing.message"), shownMessage)
                    Assertions.assertNull(runningSlangClient(project))
                }

                state.explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString()
                settings.loadState(state)
                runInEdtAndWait {
                    when (trigger) {
                        // Other platform subscribers expect a real ProjectFrameHelper, not this fixture frame.
                        Trigger.ACTIVATION ->
                            recovery.applicationActivated(TestFrame(project))

                        Trigger.VFS -> {
                            val directory =
                                checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(temporary)) {
                                    "Test directory not found in VFS: $temporary"
                                }
                            WriteAction.run<IOException?> {
                                directory.createChildData(this, slangdName)
                            }
                        }
                    }
                    PlatformTestUtil.waitWithEventsDispatching(
                        "slangd recovers after $trigger",
                        { runningSlangClient(project) != null },
                        15)
                }
            } finally {
                NativeServerSupport.stop(project)
                settings.loadState(original)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun reportsABackgroundMissOnlyIfRecoveryStillFailsWhenEditing(recovers: Boolean) {
        val fixture = NativeServerSupport.isolatedFixture("ForegroundSlangRecovery")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val settings = ProjectSettings.getInstance(project)
            val state = settings.getState()
            state.useLocalVcpkgSlangd = false
            state.explicitSlangdLocation = ""
            settings.loadState(state)
            Assumptions.assumeTrue(findExecutable(project) == null, "Requires no unrelated slangd on PATH or in Vulkan SDK")

            val editors = FileEditorManager.getInstance(project)
            var shownMessage: String? = null
            runInEdtAndWait {
                TestDialogManager.setTestDialog({ message ->
                    shownMessage = message
                    Messages.CANCEL
                }, fixture.testRootDisposable)
                TrustedProjects.setProjectTrusted(project, true)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val notes = fixture.addFileToProject("notes.txt", "notes")
                editors.openFile(notes.virtualFile, true)
                project.getService(ServerRecovery::class.java).missingExecutable()
            }

            // Let the background retry finish while the editor still shows a non-Slang file.
            Thread.sleep(500)
            runInEdtAndWait {
                Assertions.assertNull(shownMessage)
                val shader = fixture.addFileToProject("example.slang", "float value = 0;\n")
                editors.openFile(shader.virtualFile, true)
                if (recovers) {
                    state.explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString()
                    settings.loadState(state)
                    PlatformTestUtil.waitWithEventsDispatching(
                        "slangd recovers without showing the missing executable dialog",
                        { runningSlangClient(project) != null || shownMessage != null },
                        15)
                    Assertions.assertNull(shownMessage)
                } else {
                    PlatformTestUtil.waitWithEventsDispatching(
                        "the missing executable dialog appears in the Slang editor",
                        { shownMessage != null },
                        15)
                    Assertions.assertEquals(message("server.missing.message"), shownMessage)
                }
            }
        } finally {
            NativeServerSupport.stop(project)
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private class TestFrame(private val project: Project) : IdeFrame {
        private val component = JPanel()

        override fun getProject(): Project {
            return project
        }

        override fun getComponent(): JComponent {
            return component
        }

        override fun suggestChildFrameBounds(): Rectangle {
            return Rectangle()
        }

        override fun getStatusBar(): StatusBar? {
            return null
        }

        override fun getBalloonLayout(): BalloonLayout? {
            return null
        }

        override fun setFrameTitle(title: String?) {
            component.setName(title)
        }
    }
}
