package slanglsp.renderdoc

import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.paint.PaintUtil
import com.intellij.ui.scale.ScaleContext
import com.intellij.util.ui.ImageUtil
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.UIManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.editor.rendergraph.CardSymbol
import slanglsp.editor.rendergraph.Detail
import slanglsp.editor.rendergraph.GraphPalette
import slanglsp.editor.rendergraph.ReviewCategory
import slanglsp.editor.rendergraph.detailAt
import slanglsp.editor.rendergraph.fitImage
import slanglsp.editor.rendergraph.readableOn

// Painter inputs from themes/islands in IU-263.8311.190. Swing controls still use the headless LAF.
internal enum class Islands(
    val panel: Int, val text: Int, val card: Int, private val muted: Int, val selection: Int, private val link: Int,
    private val focus: Int, private val border: Int, private val separator: Int,
) {
    LIGHT(0xF7F8F9, 0x000000, 0xFFFFFF, 0x5F6269, 0xE3EBFE, 0x2F5EB9, 0x3871E1, 0xD1D3D9, 0xE9EAEE),
    DARK(0x191A1C, 0xD1D3D9, 0x26282C, 0x9FA2A8, 0x233558, 0x71A1FE, 0x3871E1, 0x40434A, 0x33353B),
    HIGH_CONTRAST(0x000000, 0xFFFFFF, 0x000000, 0xE0861F, 0x2121A6, 0xD2F53C, 0x1AEBFF, 0xC4C4C4, 0xC4C4C4);

    fun withColors(render: () -> Unit) {
        val dark = !JBColor.isBright()
        val colors = mapOf(
            "Panel.background" to panel,
            "Panel.foreground" to text,
            "ToolTip.infoForeground" to muted,
            "Label.errorForeground" to when (this) {
                LIGHT -> 0xC54E58
                DARK -> 0xF57E84
                HIGH_CONTRAST -> 0xFA3232
            },
            "Label.warningForeground" to if (this == LIGHT) 0xA56906 else 0xD59637,
            "Tree.modifiedItemForeground" to link,
            "Component.focusColor" to focus,
            "Component.borderColor" to border,
            "Separator.separatorColor" to separator,
            "Link.activeForeground" to link,
            "EditorTabs.underlinedTabBackground" to selection,
            "Slang.RenderGraph.cardBackground" to card,
        )
        val previous = colors.mapValues { (key, value) -> UIManager.put(key, Color(value)) }
        try {
            JBColor.setDark(this != LIGHT)
            render()
        } finally {
            previous.forEach { (key, value) -> UIManager.put(key, value) }
            JBColor.setDark(dark)
        }
    }
}

@Tag("gpu")
@Tag("platform")
internal class IslandsPaletteTest {
    @Test
    fun fractionalPreviewOriginsKeepRoundedCornersCleanAndMarkedPixelsVisible() = runInEdtAndWait {
        fun image() = ImageUtil.createImage(
            ScaleContext.createIdentity(), 48.0, 48.0, BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
        )
        val source = image()
        val result = image()
        val g = result.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.translate(0.25, 0.25)
            g.fitImage(source, 4, 4, 40, 40, cardSurface = Color.WHITE)
            for (x in listOf(4, 43)) {
                for (y in listOf(4, 43)) assertEquals(Color.WHITE.rgb, result.getRGB(x, y))
            }
            assertEquals(Color.BLACK.rgb, result.getRGB(24, 24))
            g.fitImage(source, 4, 4, 40, 40, sourceWidth = 48, sourceHeight = 48, pixel = 24 to 24, cardSurface = Color.WHITE)
            assertEquals(Color.BLACK.rgb, result.getRGB(4, 4))
        } finally {
            g.dispose()
        }
    }

    @Test
    fun zoomTransitionsKeepPortsAndExpandedDetailsDistinct() {
        assertEquals(Detail.OVERVIEW, detailAt(0.349))
        assertEquals(Detail.SUMMARY, detailAt(0.35))
        assertEquals(Detail.SUMMARY, detailAt(0.699))
        assertEquals(Detail.PORTS, detailAt(0.70))
        assertEquals(Detail.PORTS, detailAt(1.25))
        assertEquals(Detail.EXPANDED, detailAt(1.251))
    }

    @Test
    fun findingBadgesHaveDistinctShapesWithoutColor() = runInEdtAndWait {
        val folder = Files.createDirectories(Path.of("build", "renderdoc", "graph-samples"))
        for (theme in Islands.entries) {
            theme.withColors {
                val size = 24
                val count = CardSymbol.entries.size + ReviewCategory.entries.size
                val image = ImageUtil.createImage(
                    ScaleContext.createIdentity(), (size * count).toDouble(), size.toDouble(),
                    BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
                )
                val surface = Color(theme.card)
                val g = image.createGraphics()
                try {
                    g.color = surface
                    g.fillRect(0, 0, image.width, image.height)
                    for (symbol in CardSymbol.entries) {
                        symbol.paint(g, 4.0, 4.0, 16.0, surface)
                        g.translate(size, 0)
                    }
                    for (category in ReviewCategory.entries) {
                        category.paint(g, 4, 4, 16, surface)
                        g.translate(size, 0)
                    }
                } finally {
                    g.dispose()
                }
                ImageIO.write(image, "png", folder.resolve("${theme.name.lowercase()}-icons.png").toFile())
                // Compare binary ink masks so a recolored copy of an operation glyph fails.
                val masks = (0 until count).map { index ->
                    val pixels = image.getRGB(index * size, 0, size, size, null, 0, size)
                    pixels.map { it != surface.rgb }
                }
                assertTrue(masks.all { true in it })
                assertEquals(count, masks.distinct().size)
            }
        }
    }

    @Test
    fun graphInkRemainsReadableAcrossThemeChanges() = runInEdtAndWait {
        for (theme in Islands.entries) {
            theme.withColors {
                val canvas = Color(theme.panel)
                val palette = GraphPalette(canvas, Color(theme.text))
                assertEquals(Color(theme.card).rgb, palette.normal.surface.rgb)
                assertEquals(Color(theme.selection).rgb, palette.selected.surface.rgb)
                fun contrast(color: Color, surface: Color, minimum: Double) {
                    val ratio = ColorUtil.calculateContrastRatio(color, surface)
                    assertTrue(ratio >= minimum, "$theme: $color on $surface has contrast $ratio")
                }
                for (colors in listOf(palette.normal, palette.hovered, palette.selected, palette.unrelated)) {
                    for (color in listOf(colors.foreground, colors.secondary, colors.link)) {
                        contrast(color, colors.surface, 4.5)
                    }
                    for (symbol in CardSymbol.entries) {
                        contrast(symbol.accent.readableOn(colors.surface, colors.foreground, 3.0), colors.surface, 3.0)
                        val shader = symbol in listOf(CardSymbol.COMPUTE, CardSymbol.DRAW, CardSymbol.RAYS)
                        val tinted = shader && theme != Islands.HIGH_CONTRAST &&
                            (colors === palette.normal || colors === palette.hovered)
                        for (detail in Detail.entries) {
                            val tint = colors.headerTint(symbol, detail)
                            assertEquals(tinted, tint != null, "$theme $symbol $detail")
                            if (tint == null) continue
                            contrast(tint, colors.surface, if (detail >= Detail.PORTS && colors === palette.normal) 1.30 else 1.12)
                            contrast(symbol.accent, tint, 3.0)
                            for (ink in listOf(colors.foreground, colors.secondary, colors.link)) {
                                val adjusted = ink.readableOn(tint, colors.foreground)
                                contrast(adjusted, tint, 4.5)
                                contrast(adjusted, colors.surface, 4.5)
                            }
                        }
                    }
                    // An editor scheme can place a token of the same color as a highlighted row.
                    contrast(colors.highlight.readableOn(colors.highlight, colors.foreground), colors.highlight, 4.5)
                }
                for (color in listOf(palette.connection, palette.activePath, palette.dependency, palette.quietPath, palette.preserved,
                    palette.quietPreserved, palette.focus, palette.selectedOutline)) {
                    contrast(color, canvas, 3.0)
                }
            }
        }
    }
}
