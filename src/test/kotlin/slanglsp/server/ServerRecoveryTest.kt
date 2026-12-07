package slanglsp.server

import com.intellij.CommonBundle
import com.intellij.ide.actions.ShowSettingsUtilImpl
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.StatusBar
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.BalloonLayout
import com.intellij.ui.UiInterceptors
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import slanglsp.SlangBundle.message
import slanglsp.TestDependencies
import slanglsp.discovery.ExecutableLocator.slangdName
import slanglsp.discovery.managed.SlangPlatform
import slanglsp.editor.NativeServerSupport
import slanglsp.server.ServerConnection.findExecutable
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.settings.ExternalSlangSettings
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SettingsConfigurable

internal class ServerRecoveryTest {
    internal enum class Trigger {
        ACTIVATION,
        VFS,
        IDE_DEFAULT,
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
            val externalSlang = ExternalSlangSettings.getInstance()
            val savedDefault = externalSlang.directory
            val original = settings.getState()
            val state = settings.getState()
            state.useLocalVcpkgSlangd = false
            state.explicitSlangdLocation = if (trigger == Trigger.IDE_DEFAULT) "missing-project-override" else ""
            externalSlang.directory = ""
            settings.loadState(state)
            try {
                Assumptions.assumeTrue(
                    findExecutable(project) == null, "Requires no unrelated slangd on PATH")
                val recovery = project.getService(ServerRecovery::class.java)
                var popupShown = false
                runInEdtAndWait {
                    captureMissingPopup(fixture.testRootDisposable) { popupShown = true }
                    TrustedProjects.setProjectTrusted(project, true)
                    ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                    val file = fixture.addFileToProject("recover.slang", "float value = 0;\n")
                    FileEditorManager.getInstance(project).openFile(file.virtualFile, true)
                }
                runInEdtAndWait {
                    PlatformTestUtil.waitWithEventsDispatching(
                        "missing slangd popup is shown",
                        { popupShown },
                        15)
                    for (detected in listOf(false, true)) {
                        var checkedChoices = false
                        val manifest = temporary.resolve("vcpkg.json").takeIf { detected }
                        captureMissingPopup(fixture.testRootDisposable) { popup ->
                            assertRecoveryChoices(popup, detected)
                            checkedChoices = true
                        }
                        showMissingDaemonPopup(project, manifest)
                        Assertions.assertTrue(checkedChoices)
                    }
                    Assertions.assertNull(runningSlangClient(project))
                }

                val serverDirectory = Path.of(TestDependencies.slangd()).parent.toString()
                if (trigger != Trigger.IDE_DEFAULT) {
                    state.explicitSlangdLocation = serverDirectory
                    settings.loadState(state)
                }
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

                        Trigger.IDE_DEFAULT -> {
                            ServerConnection.setDefaultExternalDirectory(project, serverDirectory)
                            Assertions.assertEquals("missing-project-override", settings.getState().explicitSlangdLocation)
                        }
                    }
                    PlatformTestUtil.waitWithEventsDispatching(
                        "slangd recovers after $trigger",
                        { runningSlangClient(project) != null },
                        15)
                }
            } finally {
                NativeServerSupport.stop(project)
                externalSlang.directory = savedDefault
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
            Assumptions.assumeTrue(findExecutable(project) == null, "Requires no unrelated slangd on PATH")

            val editors = FileEditorManager.getInstance(project)
            var popupShown = false
            runInEdtAndWait {
                captureMissingPopup(fixture.testRootDisposable) { popupShown = true }
                TrustedProjects.setProjectTrusted(project, true)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val notes = fixture.addFileToProject("notes.txt", "notes")
                editors.openFile(notes.virtualFile, true)
                project.getService(ServerRecovery::class.java).missingExecutable()
            }

            // Let the background retry finish while the editor still shows a non-Slang file.
            Thread.sleep(500)
            runInEdtAndWait {
                Assertions.assertFalse(popupShown)
                val shader = fixture.addFileToProject("example.slang", "float value = 0;\n")
                editors.openFile(shader.virtualFile, true)
                if (recovers) {
                    state.explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString()
                    settings.loadState(state)
                    PlatformTestUtil.waitWithEventsDispatching(
                        "slangd recovers without showing the missing executable popup",
                        { runningSlangClient(project) != null || popupShown },
                        15)
                    Assertions.assertFalse(popupShown)
                } else {
                    PlatformTestUtil.waitWithEventsDispatching(
                        "the missing executable popup appears in the Slang editor",
                        { popupShown },
                        15)
                }
            }
        } finally {
            NativeServerSupport.stop(project)
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun returnsToTheSameChoiceOnBackAndWritesOnlyAfterConfirmation() {
        val fixture = NativeServerSupport.isolatedFixture("ConfirmSlangRecovery")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val manifest = Path.of(fixture.tempDirPath).resolve("vcpkg.json")
                val firstDescription = if (SlangPlatform.current() != null) {
                    message("server.missing.bundled.confirm")
                } else {
                    message("server.missing.external.confirm")
                }
                val reviews = mutableListOf<String>()
                TestDialogManager.setTestDialog({ description ->
                    Assertions.assertFalse(Files.exists(manifest))
                    reviews.add(description)
                    when (description) {
                        firstDescription -> 1 // Back
                        message("server.missing.vcpkg.confirm") -> 0 // Apply
                        else -> error("Unexpected confirmation: $description")
                    }
                }, fixture.testRootDisposable)

                captureMissingPopup(fixture.testRootDisposable) { popup ->
                    val list = selectionList(popup)
                    pressKey(list, KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
                    Assertions.assertEquals(1, list.selectedIndex)

                    captureMissingPopup(fixture.testRootDisposable) { reopened ->
                        val reopenedList = selectionList(reopened)
                        Assertions.assertEquals(1, reopenedList.selectedIndex)
                        pressKey(reopenedList, KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0))
                        val apply = applyButton(reopened)
                        pressKey(apply, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0))
                        pressKey(apply, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0, true))
                    }
                    pressKey(list, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0, true))
                }
                showMissingDaemonPopup(fixture.project, manifest)
                PlatformTestUtil.waitWithEventsDispatching(
                    "the confirmed vcpkg manifest is saved",
                    { Files.exists(manifest) && Files.readString(manifest).contains("shader-slang") },
                    15,
                )
                Assertions.assertEquals(listOf(firstDescription, message("server.missing.vcpkg.confirm")), reviews)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun opensSlangSettingsWithoutConfirmation() {
        val fixture = NativeServerSupport.isolatedFixture("SlangRecoverySettings")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                var openedSettings = false
                ApplicationManager.getApplication().replaceService(
                    ShowSettingsUtil::class.java,
                    object : ShowSettingsUtilImpl() {
                        override fun <T : Configurable?> showSettingsDialog(project: Project?, configurableClass: Class<T>) {
                            Assertions.assertSame(fixture.project, project)
                            Assertions.assertEquals(SettingsConfigurable::class.java, configurableClass)
                            openedSettings = true
                        }
                    },
                    fixture.testRootDisposable,
                )
                TestDialogManager.setTestDialog({ error("Unexpected confirmation: $it") }, fixture.testRootDisposable)
                captureMissingPopup(fixture.testRootDisposable) { popup ->
                    val link = settingsLink(popup)
                    pressKey(link, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0))
                    pressKey(link, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0, true))
                }
                showMissingDaemonPopup(fixture.project)
                Assertions.assertTrue(openedSettings)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun captureMissingPopup(parent: Disposable, onShow: (DialogWrapper) -> Unit) {
        UiInterceptors.registerPossible(parent, object : UiInterceptors.UiInterceptor<DialogWrapper>(DialogWrapper::class.java) {
            override fun doIntercept(component: DialogWrapper) {
                try {
                    Assertions.assertEquals(message("server.missing.title"), component.title)
                    onShow(component)
                } finally {
                    if (!component.isDisposed) {
                        component.close(DialogWrapper.CANCEL_EXIT_CODE)
                    }
                }
            }
        })
    }

    private fun assertRecoveryChoices(popup: DialogWrapper, hasVcpkg: Boolean) {
        val expected = buildList {
            if (hasVcpkg) {
                add(message("server.missing.vcpkg"))
            }
            if (SlangPlatform.current() != null) {
                add(message("server.missing.bundled"))
            }
            add(message("server.missing.external"))
        }
        val list = selectionList(popup)
        val apply = applyButton(popup)
        val settings = settingsLink(popup)

        Assertions.assertEquals(ListSelectionModel.SINGLE_SELECTION, list.selectionMode)
        Assertions.assertEquals(expected.size, list.model.size)
        Assertions.assertEquals(0, list.selectedIndex)
        Assertions.assertTrue(apply.isFocusable)
        Assertions.assertEquals(true, apply.action.getValue(DialogWrapper.DEFAULT_ACTION))
        Assertions.assertEquals(UIUtil.removeMnemonic(CommonBundle.getApplyButtonText()), apply.text)
        Assertions.assertEquals(message("server.missing.open.settings"), settings.text)
        Assertions.assertTrue(settings.isFocusable)
        assertChoiceHighlightAlignedWithPrompt(list)
    }

    private fun <T> assertChoiceHighlightAlignedWithPrompt(list: JBList<T>) {
        val panel = list.parent as JComponent
        panel.size = panel.preferredSize
        UIUtil.layoutRecursively(panel)

        val prompt = UIUtil.findComponentsOfType(panel, JLabel::class.java).single { it.labelFor === list }
        val bounds = list.getCellBounds(0, 0)
        val selected = paintFirstChoice(list, bounds.size, selected = true)
        val unselected = paintFirstChoice(list, bounds.size, selected = false)
        val middle = bounds.height / 2
        val selectionOffset = (0 until bounds.width).first { selected.getRGB(it, middle) != unselected.getRGB(it, middle) }
        Assertions.assertEquals(prompt.x, list.x + bounds.x + selectionOffset)
    }

    private fun <T> paintFirstChoice(list: JBList<T>, size: Dimension, selected: Boolean): BufferedImage {
        val renderer = list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(0), 0, selected, true)
            as JComponent
        renderer.size = size
        UIUtil.layoutRecursively(renderer)

        val image = BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            renderer.paint(graphics)
        } finally {
            graphics.dispose()
        }
        return image
    }

    private fun selectionList(popup: DialogWrapper): JBList<*> =
        popup.preferredFocusedComponent as JBList<*>

    private fun applyButton(popup: DialogWrapper): JButton =
        UIUtil.findComponentsOfType(selectionList(popup).parent as JComponent, JButton::class.java)
            .single { it.action?.getValue(DialogWrapper.DEFAULT_ACTION) == true }

    private fun settingsLink(popup: DialogWrapper): ActionLink =
        UIUtil.findComponentsOfType(selectionList(popup).parent as JComponent, ActionLink::class.java)
            .single { it.text == message("server.missing.open.settings") }

    private fun pressKey(component: JComponent, key: KeyStroke) {
        val binding = component.inputMap.get(key)
        val action = checkNotNull(component.actionMap.get(binding))
        action.actionPerformed(ActionEvent(component, ActionEvent.ACTION_PERFORMED, null))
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
