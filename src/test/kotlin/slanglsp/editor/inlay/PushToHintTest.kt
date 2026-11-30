package slanglsp.editor.inlay

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.server.nativeclient.SlangInlayHints
import slanglsp.settings.project.ProjectSettings

internal class PushToHintTest {
    @Test
    fun controlAloneShowsHintsButAChordHidesThem() {
        val modifier = HintModifier()
        val control = InputEvent.CTRL_DOWN_MASK
        assertEquals(HintModifier.Change.SHOW, modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_CONTROL, control))
        assertNull(modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_CONTROL, control))
        assertEquals(HintModifier.Change.HIDE, modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_P, control))
        assertNull(modifier.update(KeyEvent.KEY_RELEASED, KeyEvent.VK_P, control))
        assertEquals(HintModifier.Change.HIDE, modifier.update(KeyEvent.KEY_RELEASED, KeyEvent.VK_CONTROL, 0))

        val shifted = control or InputEvent.SHIFT_DOWN_MASK
        assertNull(modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_CONTROL, shifted))
        modifier.reset()
        assertEquals(HintModifier.Change.SHOW, modifier.update(KeyEvent.KEY_PRESSED, KeyEvent.VK_CONTROL, control))
    }

    @Test
    fun showsSourceAndServerInlaysThenRemovesThemWithoutWaitingForHighlighting() {
        val fixture = NativeServerSupport.isolatedFixture("SlangPushToHint")
        runInEdtAndWait { fixture.setUp() }
        try {
            val source = """
                struct Material { float roughness; }
                float weight(float strength) { return strength; }
                float evaluate()
                {
                    Material material = {0.5};
                    return material.roughness + weight(0.25);
                }
            """.trimIndent()
            lateinit var file: PsiFile
            lateinit var editor: Editor
            lateinit var service: PushToHint
            runInEdtAndWait {
                val config = ProjectSettings.getInstance(fixture.project)
                config.setState(config.getState().copy(inlayHintsOnControl = true, enableInlayHintsForParameterNames = true))
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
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
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }
}
