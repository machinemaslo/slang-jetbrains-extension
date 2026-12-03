package slanglsp.editor.navigation.cpp

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.MouseShortcut
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.reflection.CppTarget
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.ReflectionRelationship

internal class FindCppUsagesActionTest {
    @Test
    fun actionsAreRegisteredAndLookupCanStartOnNonStructIdentifiers() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(factory.createLightFixtureBuilder("ReflectionAction").fixture)
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val source = "struct Material { float roughness; }; void inspect(Material value) {}"
                val file = fixture.addFileToProject("material.slang", source)
                assertEquals("Material", slangIdentifierAt(file, source.indexOf("Material"))?.text)
                assertEquals("roughness", slangIdentifierAt(file, source.indexOf("roughness") + 2)?.text)
                assertEquals("inspect", slangIdentifierAt(file, source.indexOf("inspect"))?.text)
                assertNull(slangIdentifierAt(file, 1))
                assertNull(slangIdentifierAt(file, source.indexOf("roughness") + "roughness".length))
                val actions = ActionManager.getInstance()
                assertInstanceOf(FindCppUsagesAction::class.java, actions.getAction("Slang.FindCppUsages"))
                assertInstanceOf(GotoGeneratedCppAction::class.java, actions.getAction("Slang.GotoGeneratedCpp"))
                assertInstanceOf(GotoSlangSourceAction::class.java, actions.getAction("Slang.GotoSlangSource"))
                assertInstanceOf(ManageReflectionHelperAction::class.java, actions.getAction("Slang.ManageReflectionHelper"))

                fixture.configureFromExistingVirtualFile(file.virtualFile)
                val editor = fixture.editor
                editor.contentComponent.setSize(800, 200)
                editor.caretModel.moveToOffset(source.indexOf("Material"))
                val roughness = source.indexOf("roughness") + 2
                val point = editor.offsetToXY(roughness)
                val click = MouseEvent(
                    editor.contentComponent, MouseEvent.MOUSE_RELEASED, 0, InputEvent.CTRL_DOWN_MASK,
                    point.x + 1, point.y + 1, 1, false, MouseEvent.BUTTON2,
                )
                assertEquals("roughness", cppReflectionMouseOffset(editor, click)?.let { slangIdentifierAt(file, it)?.text })

                val editorPoint = SwingUtilities.convertPoint(editor.contentComponent, click.point, editor.component)
                val windowClick = MouseEvent(
                    editor.component, MouseEvent.MOUSE_RELEASED, 0, InputEvent.CTRL_DOWN_MASK,
                    editorPoint.x, editorPoint.y, 1, false, MouseEvent.BUTTON2,
                )
                assertEquals(cppReflectionMouseOffset(editor, click), cppReflectionMouseOffset(editor, windowClick))

                val location = ReflectionLocation(file.virtualFile, 0, 0, 1)
                val field = CppTarget("roughness", location, ReflectionRelationship.DECLARATION)
                val offset = CppTarget("0", location, ReflectionRelationship.DERIVED_VALUE)
                assertEquals(listOf(field), CppUsageSearch.Mode.FIND_USAGES.targets(listOf(offset, field)))
                assertEquals(emptyList<CppTarget>(), CppUsageSearch.Mode.FIND_USAGES.targets(listOf(offset)))
                assertEquals(listOf(field, offset), CppUsageSearch.Mode.GO_TO_GENERATED.targets(listOf(offset, field)))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun exposesKeyboardAndMouseBindingsInTheDefaultKeymap() {
        val manager = KeymapManager.getInstance()
        val keymap = manager.activeKeymap
        val usagesKey = KeyStroke.getKeyStroke(if (SystemInfo.isMac) "meta alt shift Y" else "alt shift W")
        val navigateKey = KeyStroke.getKeyStroke(if (SystemInfo.isMac) "meta alt shift D" else "alt shift N")
        val modifier = if (SystemInfo.isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK

        val usagesClick = MouseShortcut(MouseEvent.BUTTON2, modifier, 1)
        val typeClick = MouseShortcut(MouseEvent.BUTTON1, modifier or InputEvent.SHIFT_DOWN_MASK, 1)
        assertEquals(listOf("Slang.FindCppUsages"), keymap.getActionIds(usagesKey).toList())
        assertEquals(listOf("Slang.GotoGeneratedCpp"), keymap.getActionIds(navigateKey).toList())
        assertEquals(listOf("Slang.FindCppUsages"), keymap.getActionIds(usagesClick))
        assertTrue(IdeActions.ACTION_GOTO_TYPE_DECLARATION in keymap.getActionIds(typeClick))

        val sublime = manager.getKeymap(if (SystemInfo.isMac) "Sublime Text (Mac OS X)" else "Sublime Text")
        assertEquals(listOf("EditorAddRectangularSelectionOnMouseDrag"), checkNotNull(sublime).getActionIds(usagesClick))
    }
}
