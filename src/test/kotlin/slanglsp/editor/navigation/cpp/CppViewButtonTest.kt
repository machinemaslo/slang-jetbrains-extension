package slanglsp.editor.navigation.cpp

import com.intellij.testFramework.runInEdtAndWait
import javax.swing.JButton
import javax.swing.JLabel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class CppViewButtonTest {
    @Test
    fun keepsTheButtonBesideTheTitleInsideItsCell() = runInEdtAndWait {
        val title = JLabel("<html>Slang symbol <b>PlaygroundMaterial</b></html>")
        val button = JButton("C++ View")
        val textWidth = title.preferredSize.width

        placeNextToTitle(title, button)
        val preferred = title.preferredSize
        title.setSize(preferred.width + 100, preferred.height)
        title.doLayout()

        assertSame(title, button.parent)
        assertTrue(button.x > textWidth)
        assertTrue(button.x + button.width <= preferred.width)
        assertEquals(button.preferredSize, button.size)

        title.setSize(preferred.width - 20, preferred.height)
        title.doLayout()
        assertTrue(button.x + button.width <= title.width)
    }
}
