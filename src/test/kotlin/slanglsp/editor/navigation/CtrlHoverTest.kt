package slanglsp.editor.navigation

import com.intellij.codeInsight.navigation.CtrlMouseHandler2
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.MouseShortcut
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.MouseEvent
import kotlin.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.analysis.AnalysisDeadline
import slanglsp.editor.NativeServerSupport

internal class CtrlHoverTest {
    @Test
    fun usagePopupClearsTheUnderlineWithoutAnEditorKeyRelease() {
        val fixture = NativeServerSupport.isolatedFixture("SlangCtrlHoverPopup")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val file = fixture.addFileToProject("hover.slang", "float use() { return sin(1.0); }\n")
                val editor = EditorFactory.getInstance().createEditor(file.fileDocument, fixture.project)
                try {
                    val handler = fixture.project.service<CtrlMouseHandler2>()
                    val shortcut = KeymapManager.getInstance().activeKeymap.getShortcuts(IdeActions.ACTION_GOTO_DECLARATION)
                        .filterIsInstance<MouseShortcut>()
                        .first { it.button == MouseEvent.BUTTON1 && it.clickCount == 1 }
                    val offset = file.text.indexOf("sin")
                    val position = editor.offsetToLogicalPosition(offset)
                    val move = MouseEvent(
                        editor.contentComponent, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(),
                        shortcut.modifiers, 0, 0, 0, false,
                    )
                    handler.mouseMoved(
                        EditorMouseEvent(
                            editor, move, EditorMouseEventArea.EDITING_AREA, offset, position,
                            editor.logicalToVisualPosition(position), true, null, null, null,
                        ),
                    )
                    fun hasUnderline() = editor.markupModel.allHighlighters.any {
                        it.layer == HighlighterLayer.HYPERLINK && it.startOffset == offset
                    }
                    PlatformTestUtil.waitWithEventsDispatching("Slang Ctrl-hover underline appears", ::hasUnderline, 5)

                    UsagePopup.clearEditorHover(editor)

                    assertFalse(hasUnderline())
                } finally {
                    UsagePopup.clearEditorHover(editor)
                    EditorFactory.getInstance().releaseEditor(editor)
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun providesTheHoverTargetWithoutWaitingForLanguageServerAnalysis() {
        val fixture = NativeServerSupport.isolatedFixture("SlangCtrlHover")
        val text = "float use() { return sin(1.0); } // not a link\n"
        runInEdtAndWait { fixture.setUp() }
        var editor: Editor? = null
        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                file = fixture.addFileToProject("hover.slang", text)
                // A detached editor lets us exercise Ctrl-hover without starting slangd.
                editor = EditorFactory.getInstance().createEditor(file.fileDocument, fixture.project)
            }
            val sourceEditor = checkNotNull(editor)
            val handler = SymbolDeclarationHandler()
            val offset = text.indexOf("sin")
            runReadActionBlocking {
                // A zero analysis budget makes synchronous LSP resolution fail deterministically.
                AnalysisDeadline.open(Duration.ZERO).use {
                    val source = checkNotNull(file.findElementAt(offset + 1))
                    val targets = handler.getGotoDeclarationTargets(source, offset + 1, sourceEditor)
                    val target = assertInstanceOf(DeferredNavigationTarget::class.java, targets?.singleOrNull())
                    assertTrue(target.canNavigate())
                    assertEquals(TextRange(offset, offset + 3), target.textRange)

                    val commentOffset = text.indexOf("not a link")
                    val comment = checkNotNull(file.findElementAt(commentOffset))
                    assertNull(handler.getGotoDeclarationTargets(comment, commentOffset, sourceEditor))
                }
            }
        } finally {
            runInEdtAndWait {
                try {
                    editor?.let { EditorFactory.getInstance().releaseEditor(it) }
                } finally {
                    fixture.tearDown()
                }
            }
        }
    }
}
