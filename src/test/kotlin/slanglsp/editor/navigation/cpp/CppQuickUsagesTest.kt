package slanglsp.editor.navigation.cpp

import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.awt.Point
import javax.swing.JRootPane
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

internal class CppQuickUsagesTest {
    @Test
    fun opensTheGeneratedDeclarationInAFileEditorWithoutSelectingIt() {
        val fixture = RealEditorManagerFixture()
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait { fixture.verifyBackgroundOpen() }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    class RealEditorManagerFixture : FileEditorManagerTestCase() {
        init {
            name = "testCppBackgroundEditor"
        }

        public override fun tearDown() {
            super.tearDown()
        }

        fun verifyBackgroundOpen() {
            val shader = myFixture.addFileToProject("shader.slang", "struct Material {};").virtualFile
            val header = myFixture.addFileToProject("generated.hpp", "struct Material {};").virtualFile
            val editors = FileEditorManagerEx.getInstanceEx(project)
            editors.openFile(shader, true)
            Assertions.assertEquals(shader, editors.selectedFiles.single())
            Assertions.assertNull(openedTextEditor(editors, header))

            val opening = openBackgroundFileEditor(editors, header)
            PlatformTestUtil.waitWithEventsDispatching("Background header editor opens", { opening.isDone }, 10)
            val opened = checkNotNull(opening.join())

            val target = opened.allEditors.filterIsInstance<TextEditor>().first().editor
            Assertions.assertSame(target, openedTextEditor(editors, header))
            Assertions.assertEquals(shader, editors.selectedFiles.single())

            val originalParent = target.component.parent
            val originalRoot = SwingUtilities.getRootPane(target.contentComponent)
            val popupRoot = JRootPane()
            val restore = checkNotNull(hostPopupEditor(target, popupRoot.layeredPane, Point(0, 0)))
            try {
                Assertions.assertSame(popupRoot.layeredPane, target.component.parent)
                Assertions.assertSame(popupRoot, SwingUtilities.getRootPane(target.contentComponent))
                Assertions.assertEquals(shader, editors.selectedFiles.single())
            } finally {
                restore()
            }
            Assertions.assertSame(originalParent, target.component.parent)
            Assertions.assertSame(originalRoot, SwingUtilities.getRootPane(target.contentComponent))
        }
    }
}
