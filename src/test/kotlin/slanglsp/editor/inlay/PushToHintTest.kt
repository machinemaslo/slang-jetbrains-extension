package slanglsp.editor.inlay

import com.intellij.codeInsight.hints.InlayHintsSettings
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.initializers.initializerHints
import slanglsp.replaceAllText
import slanglsp.server.ServerSettings
import slanglsp.server.nativeclient.SlangInlayHints
import slanglsp.settings.project.ProjectSettings

internal class PushToHintTest {
    @Test
    fun doublePressShowsHintsUntilReleaseOrAChord() {
        val modifier = HintModifier()
        val control = InputEvent.CTRL_DOWN_MASK
        fun press(time: Long, modifiers: Int = control) =
            modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_CONTROL, modifiers, time)
        fun release(time: Long) =
            modifier.update(KeyEvent.KEY_RELEASED, KeyEvent.VK_CONTROL, 0, time)

        assertNull(press(0))
        assertNull(press(10))
        assertNull(release(20))
        assertEquals(HintModifier.Change.SHOW, press(100))
        assertEquals(HintModifier.Change.HIDE, release(150))

        assertNull(press(200))
        assertNull(release(250))
        assertNull(press(1000, control or InputEvent.SHIFT_DOWN_MASK))
        assertNull(release(1050))
        assertNull(press(1100))
        assertNull(release(1150))
        assertNull(press(2000))
        assertNull(release(2050))
        assertEquals(HintModifier.Change.SHOW, press(2100))
        assertEquals(HintModifier.Change.HIDE, modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_P, control, 2150))
        assertNull(release(2200))
    }

    @Test
    fun showsSourceAndServerInlaysThenRemovesThemWithoutWaitingForHighlighting() {
        val fixture = NativeServerSupport.isolatedFixture("SlangPushToHint")
        runInEdtAndWait { fixture.setUp() }
        try {
            val source = """
                import support;
                struct Material { float roughness; }
                float weight(float strength) { return strength; }
                float evaluate()
                {
                    Material material = {0.5};
                    return material.roughness + weight(0.25) + bias();
                }
            """.trimIndent()
            lateinit var file: PsiFile
            lateinit var dependency: PsiFile
            lateinit var editor: Editor
            lateinit var service: PushToHint
            runInEdtAndWait {
                val config = ProjectSettings.getInstance(fixture.project)
                config.setState(config.getState().copy(inlayHintsOnControl = true, enableInlayHintsForParameterNames = true))
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    dependency = fixture.addFileToProject("support.slang", "module support;\npublic float bias() { return 0.0; }")
                    file = fixture.addFileToProject("hints.slang", source)
                    file.virtualFile.parent.path
                }
                val editors = FileEditorManager.getInstance(fixture.project)
                editors.openFile(file.virtualFile, true)
                editor = checkNotNull(editors.selectedTextEditor)
                service = fixture.project.service<PushToHint>()
                assertFalse(SlangInlayHints(fixture.project).shouldAskServerForInlayHints(file.virtualFile))
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val initializers = runReadActionBlocking { initializerHints(file) }
            assertEquals(listOf("roughness"), initializers.map { it.name })
            assertSame(initializers, runReadActionBlocking { initializerHints(file) })

            val offsets = listOf(source.indexOf("0.5"), source.indexOf("0.25"))
            fun counts(): List<Int> = offsets.map { editor.inlayModel.getInlineElementsInRange(it, it).size }
            runInEdtAndWait {
                assertEquals(listOf(0, 0), counts())
                service.show(editor)
            }
            assertNotNull(NativeServerSupport.awaitResult {
                var matching = false
                runInEdtAndWait { matching = counts() == listOf(1, 1) }
                true.takeIf { matching }
            }, "The initializer label and requested parameter label should both be visible")
            runInEdtAndWait {
                service.hide()
                assertEquals(listOf(0, 0), counts())
            }
            fun preparedHints() = runBlocking { service.collect(editor, editor.document.modificationStamp) }
            fun refreshedHints(previous: List<PushToHint.Hint>, change: String): List<PushToHint.Hint> =
                checkNotNull(NativeServerSupport.awaitResult {
                    preparedHints().takeIf { it !== previous && it.any { hint -> hint.offset == offsets[1] } }
                }) { "Expected fresh server hints after $change" }

            val prepared = preparedHints()
            assertEquals("roughness:", prepared.single { it.offset == offsets[0] }.text)
            assertTrue(prepared.any { it.offset == offsets[1] })
            assertSame(prepared, preparedHints())
            val stamp = editor.document.modificationStamp
            runInEdtAndWait {
                FileEditorManager.getInstance(fixture.project).openFile(dependency.virtualFile, false)
            }
            val afterOpen = refreshedHints(prepared, "opening a dependency")
            runInEdtAndWait {
                val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(dependency))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceAllText(document.text.replace("0.0", "1.0"))
                }
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
            }
            val afterDependencyEdit = refreshedHints(afterOpen, "an unsaved dependency edit")
            runInEdtAndWait {
                FileEditorManager.getInstance(fixture.project).closeFile(dependency.virtualFile)
            }
            val afterClose = refreshedHints(afterDependencyEdit, "closing a dependency")
            ServerSettings.invalidateAnalysis(fixture.project)
            val afterServerChange = refreshedHints(afterClose, "a server generation change")
            assertEquals(stamp, editor.document.modificationStamp)
            assertSame(afterServerChange, preparedHints())

            runInEdtAndWait {
                val config = ProjectSettings.getInstance(fixture.project)
                config.setState(config.state.copy(enableInlayHintsForParameterNames = false))
                service.show(editor)
            }
            assertNotNull(NativeServerSupport.awaitResult {
                var matching = false
                runInEdtAndWait { matching = counts() == listOf(1, 0) }
                true.takeIf { matching }
            }, "The initializer label remains visible when parameter hints are disabled")
            runInEdtAndWait {
                service.hide()
                assertEquals(listOf(0, 0), counts())
            }
            val afterSettings = preparedHints()
            assertNotSame(afterServerChange, afterSettings)
            assertFalse(afterSettings.any { it.offset == offsets[1] })
            assertSame(afterSettings, preparedHints())
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    editor.document.replaceAllText(source.replace("roughness", "smoothness"))
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
                }
            }
            val afterEdit = preparedHints()
            assertTrue(afterEdit.any { it.text == "smoothness:" })
            assertNotSame(afterSettings, afterEdit)
            assertSame(afterEdit, preparedHints())

            disableAndRestoreGlobalInlays()
            val afterGlobalDisable = preparedHints()
            assertNotSame(afterEdit, afterGlobalDisable)
            assertEquals(afterEdit, afterGlobalDisable)
            runInEdtAndWait {
                val config = ProjectSettings.getInstance(fixture.project)
                config.setState(config.state.copy(inlayVisibility = ProjectSettings.InlayVisibility.ALWAYS))
                assertTrue(SlangInlayHints(fixture.project).shouldAskServerForInlayHints(file.virtualFile))
            }
            assertTrue(preparedHints().isEmpty())
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Suppress("UnstableApiUsage") // Exercise the same settings event that the IDE's global toggle sends.
    private fun disableAndRestoreGlobalInlays() = runInEdtAndWait {
        val settings = InlayHintsSettings.instance()
        val enabled = settings.hintsEnabledGlobally()
        try {
            settings.setEnabledGlobally(false)
        } finally {
            settings.setEnabledGlobally(enabled)
        }
    }
}
