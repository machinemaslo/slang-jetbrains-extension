package slanglsp.editor.navigation.cpp

import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.awt.Point
import javax.swing.JLayeredPane
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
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

    private class RealEditorManagerFixture : FileEditorManagerTestCase() {
        init {
            name = "testCppBackgroundEditor"
        }

        public override fun tearDown() {
            super.tearDown()
        }

        fun verifyBackgroundOpen() {
            val shader = myFixture.addFileToProject("shader.slang", "struct Material {};").virtualFile
            val header = myFixture.addFileToProject("generated.hpp", "struct Material {};").virtualFile
            val editors = checkNotNull(manager)
            editors.openFile(shader, true)
            assertEquals(shader, editors.currentFile)

            val opening = openBackgroundFileEditor(editors, header)
            PlatformTestUtil.waitWithEventsDispatching("Background header editor opens", { opening.isDone }, 10)
            val opened = checkNotNull(opening.join())

            val target = opened.allEditors.filterIsInstance<TextEditor>().first().editor
            assertEquals(shader, editors.currentFile)

            val originalParent = target.component.parent
            val pane = JLayeredPane()
            val restore = checkNotNull(hostPopupEditor(target, pane, Point(0, 0)))
            try {
                assertSame(pane, target.component.parent)
                assertEquals(shader, editors.currentFile)
            } finally {
                restore()
            }
            assertSame(originalParent, target.component.parent)
        }
    }
}
