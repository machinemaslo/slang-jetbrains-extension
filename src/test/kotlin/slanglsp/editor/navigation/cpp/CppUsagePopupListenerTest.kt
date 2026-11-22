package slanglsp.editor.navigation.cpp

import com.intellij.openapi.actionSystem.MouseShortcut
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class CppUsagePopupListenerTest {
    @Test
    fun matchesTheConfiguredMouseShortcutWithoutThePressedButtonMask() = runInEdtAndWait {
        val component = JPanel()

        fun press(modifiers: Int, clicks: Int) = MouseEvent(
            component, MouseEvent.MOUSE_PRESSED, 0, modifiers, 1, 1, clicks, false, MouseEvent.BUTTON1,
        )

        val button = InputEvent.BUTTON1_DOWN_MASK
        for (modifier in listOf(InputEvent.CTRL_DOWN_MASK, InputEvent.META_DOWN_MASK)) {
            val expected = MouseShortcut(MouseEvent.BUTTON1, modifier, 1)
            assertEquals(expected, cppPopupMouseShortcut(press(modifier or button, 1)))
            assertNull(cppPopupMouseShortcut(press(modifier or button, 2)))
        }
        assertNull(cppPopupMouseShortcut(press(button, 1)))
    }
}
