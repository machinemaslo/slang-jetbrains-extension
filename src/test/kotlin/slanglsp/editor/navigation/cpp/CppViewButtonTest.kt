package slanglsp.editor.navigation.cpp

import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.dsl.builder.panel
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation.Lookup

internal class CppViewButtonTest {
    @Test
    fun offersHeaderOnlyWhenEveryCandidateBuildIsMissingMetadataAndNoHelperIsFound() {
        val missing = Lookup.Rejected(Unavailable.MISSING_PACK)
        assertEquals(CppViewButton.Link.ADD_HEADER, CppViewButton.chooseLink(sequenceOf(missing)) { true })
        assertNull(CppViewButton.chooseLink(sequenceOf(missing)) { false })
        assertNull(CppViewButton.chooseLink(emptySequence()) { error("Unexpected header lookup") })

        for (reason in Unavailable.entries - Unavailable.MISSING_PACK) {
            val results = sequenceOf(missing, Lookup.Rejected(reason))
            assertNull(CppViewButton.chooseLink(results) { error("Unexpected header lookup for $reason") })
        }
    }

    @Test
    fun matchesTheSlangHeaderRatherThanTheCppHeaderDuringTheReturnHandoff() = runInEdtAndWait {
        val type = SlangBundle.message("symbol.description")
        val cpp = JLabel("<html>Usages of <b>Material</b></html>")
        val otherSlang = JLabel("<html><b>$type</b>&nbsp;<b>OtherMaterial</b></html>")
        val unnamedSlang = JLabel("<html><b>$type</b>&nbsp;<b></b></html>")
        val slang = JLabel("<html><b>$type</b>&nbsp;<b>Material</b></html>")

        assertNull(CppViewButton.findTitle(sequenceOf(cpp), "Material"))
        assertNull(CppViewButton.findTitle(sequenceOf(cpp, otherSlang), "Material"))
        assertSame(unnamedSlang, CppViewButton.findTitle(sequenceOf(cpp, unnamedSlang), "Material"))
        assertSame(slang, CppViewButton.findTitle(sequenceOf(cpp, unnamedSlang, otherSlang, slang), "Material"))
    }

    @Test
    fun keepsTheButtonBesideTheTitleInsideItsCell() = runInEdtAndWait {
        val title = JLabel("<html>Slang symbol <b>PlaygroundMaterial</b></html>")
        val button = JButton("C++ View")
        val textWidth = title.preferredSize.width
        val status = JLabel("3 usages")
        val header = panel {
            row {
                cell(title).resizableColumn()
                cell(status)
            }
        }

        val cell = checkNotNull(placeNextToTitle(title, button))
        header.size = header.preferredSize
        header.doLayout()
        cell.doLayout()

        assertSame(header, cell.parent)
        assertSame(cell, title.parent)
        assertSame(cell, button.parent)
        assertTrue(cell.x + cell.width <= status.x)
        assertTrue(button.x > textWidth)
        assertTrue(button.x + button.width <= cell.width)
        assertEquals(button.preferredSize, button.size)
        assertNull(placeNextToTitle(title, JButton()))

        header.setSize(header.width - 20, header.height)
        header.doLayout()
        cell.doLayout()
        assertTrue(title.width < textWidth)
        assertEquals(button.preferredSize, button.size)
        assertTrue(cell.x + button.x + button.width <= status.x)
    }

    @Test
    fun clipsAnOversizeHtmlTitleBeforeTheLinkWhenThePopupCannotGrow() = runInEdtAndWait {
        val title = JLabel("<html><b>ExtremelyLongCppTypeNameWithoutAnyPossibleBreak</b></html>")
        title.foreground = Color.BLACK
        val button = object : JButton("Slang View") {
            override fun paintComponent(graphics: Graphics) {}
            override fun paintBorder(graphics: Graphics) {}
        }
        JPanel().add(title)
        val cell = checkNotNull(placeNextToTitle(title, button))
        cell.size = Dimension(button.preferredSize.width + 80, cell.preferredSize.height)
        cell.doLayout()

        assertTrue(title.width < title.preferredSize.width)
        assertTrue(title.x + title.width < button.x)
        assertEquals(button.preferredSize, button.size)

        val image = BufferedImage(cell.width, cell.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            cell.paint(graphics)
        } finally {
            graphics.dispose()
        }
        assertTrue((0 until title.width).any { x -> (0 until cell.height).any { y -> image.getRGB(x, y) != 0 } })
        for (x in button.x until cell.width) {
            for (y in 0 until cell.height) {
                assertEquals(0, image.getRGB(x, y), "Title painted into the link at ($x, $y)")
            }
        }
    }

    @Test
    fun showsSearchStatusWithoutMovingTheLinkAndAllowsRetry() = runInEdtAndWait {
        val title = JLabel("Slang symbol Material")
        val button = JButton()
        JPanel().add(title)
        button.setCppViewSearching(true)
        val searchingSize = button.preferredSize
        button.setCppViewSearching(false)
        val cell = checkNotNull(placeNextToTitle(title, button, searchingSize))
        cell.size = cell.preferredSize
        cell.doLayout()
        val readyX = button.x

        button.setCppViewSearching(true)
        cell.doLayout()
        assertEquals(readyX, button.x)
        assertEquals(searchingSize, button.size)
        assertFalse(button.isEnabled)
        assertEquals(SlangBundle.message("cpp.usages.quick.searching"), button.text)

        button.setCppViewSearching(false)
        assertTrue(button.isEnabled)
        assertEquals(SlangBundle.message("cpp.usages.quick.view"), button.text)
    }
}
