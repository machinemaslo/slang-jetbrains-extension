package slanglsp.renderdoc

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.ActionLink
import com.intellij.ui.paint.PaintUtil
import com.intellij.ui.scale.JBUIScale
import com.intellij.ui.scale.ScaleContext
import com.intellij.util.ui.ImageUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.event.FocusEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.JLabel
import kotlin.math.roundToInt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import slanglsp.editor.rendergraph.Card
import slanglsp.editor.rendergraph.CardSymbol
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.GraphPalette
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.editor.rendergraph.SelectionRow
import slanglsp.editor.rendergraph.ShaderReviewModel
import slanglsp.editor.rendergraph.readableOn
import slanglsp.editor.rendergraph.version
import slanglsp.gpu.graph.CARD_HEADER
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.fieldCenter
import slanglsp.highlighting.SyntaxColors

internal fun assertInspectorTypography(inspector: GraphInspector, name: String) {
    val title = UIUtil.findComponentsOfType(inspector, JLabel::class.java).single { it.text == name }
    assertEquals(JBFont.regular().size, title.font.size)
    assertTrue(title.font.isBold || title.font.fontName.endsWith("SemiBold", ignoreCase = true))
    val links = UIUtil.findComponentsOfType(inspector.views, ActionLink::class.java)
    assertTrue(links.isNotEmpty())
    for (link in links) assertFalse(link.font.isBold, link.text)
}

internal fun assertConnectionSelection(inspector: GraphInspector) {
    val selection = UIUtil.findComponentsOfType(inspector.views, SelectionRow::class.java).single()
    assertTrue(selection.selected)
    assertFalse(UIUtil.findComponentsOfType(selection, ActionLink::class.java).single().font.isBold)
}

internal fun renderSidebar(panel: JComponent, name: String, width: Int = 320, height: Int = 480) {
    // addNotify starts the real visibility observers, but there is no native window for
    // the JDK accessibility bridge to query when the caret or component moves.
    if (panel.isShowing && javax.swing.SwingUtilities.getWindowAncestor(panel) == null) {
        for (area in UIUtil.findComponentsOfType(panel, javax.swing.text.JTextComponent::class.java)) {
            area.caretListeners.filter { it === area.accessibleContext }.forEach(area::removeCaretListener)
            area.componentListeners.filter { it.javaClass.enclosingClass?.isInstance(area.accessibleContext) == true }
                .forEach(area::removeComponentListener)
        }
    }
    // The headless Metal disclosure icon dereferences a null component in the IDE tree painter.
    val trees = UIUtil.findComponentsOfType(panel, javax.swing.JTree::class.java)
    val original = trees.associateWith { it.ui }
    try {
        trees.forEach { it.setUI(javax.swing.plaf.basic.BasicTreeUI()) }
        paintSidebar(panel, name, width, height)
    } finally {
        original.forEach { (tree, ui) -> tree.setUI(ui) }
    }
}

internal fun renderNarrowInspector(create: () -> GraphInspector) {
    val original = JBUIScale.scale(1f)
    try {
        for (scale in listOf(1f, 1.5f, 2f)) {
            JBUIScale.setUserScaleFactorForTest(scale)
            val inspector = create()
            val width = JBUIScale.scale(260)
            paintSidebar(inspector, "narrow-${(scale * 100).toInt()}", width, JBUIScale.scale(640))
            assertTrue(inspector.views.width in 1..width)
            assertTrue(inspector.views.accessibleContext.accessibleName.isNotBlank())
            assertTrue(inspector.image.picture.canvas.height > 0)
        }
    } finally {
        JBUIScale.setUserScaleFactorForTest(original)
    }
}

private fun paintSidebar(panel: JComponent, name: String, width: Int = 320, height: Int = 480) {
    val folder = Path.of("build", "renderdoc", "graph-samples").toAbsolutePath()
    Files.createDirectories(folder)
    fun layout(component: java.awt.Container) {
        component.doLayout()
        component.components.filterIsInstance<java.awt.Container>().forEach(::layout)
    }
    panel.setSize(width, height)
    repeat(2) { layout(panel) }
    val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
    val graphics = image.createGraphics()
    try {
        panel.paint(graphics)
    } finally {
        graphics.dispose()
    }
    ImageIO.write(image, "png", folder.resolve("$name.png").toFile())
    val colors = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    assertTrue(colors.asSequence().distinct().take(6).count() == 6, "Empty sidebar: $name")
}

/** Export a graph region with the graph origin pinned to the top left. */
internal fun renderRegion(canvas: GraphCanvas, ids: Collection<NodeId>, name: String, zoom: Int = 100) {
    val boxes = ids.map(canvas.graphLayout.boxes::getValue)
    val scale = JBUIScale.scale(1f) * zoom / 100
    val x = boxes.minOf { it.x } - 16
    val y = boxes.minOf { it.y } - 24
    val width = ((boxes.maxOf { it.right } + 16 - x) * scale).toInt()
    val height = ((boxes.maxOf { it.bottom } + 24 - y) * scale).toInt()
    val image = ImageUtil.createImage(
        ScaleContext.createIdentity(), width.toDouble(), height.toDouble(), BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
    )
    val graphics = image.createGraphics()
    try {
        graphics.translate(-x * scale.toDouble(), -y * scale.toDouble())
        canvas.paint(graphics)
    } finally {
        graphics.dispose()
    }
    val folder = Path.of("build", "renderdoc", "graph-samples").toAbsolutePath()
    Files.createDirectories(folder)
    ImageIO.write(image, "png", folder.resolve("$name.png").toFile())
}

private fun checkScaledPorts(scene: GraphScene, pass: Card, writer: FrameEdge, sample: ByteArray) {
    val original = JBUIScale.scale(1f)
    val output = pass.outputs.single()
    val cards = listOf(pass.node.id, writer.version)
    try {
        for (ui in listOf(1f, 1.5f, 2f)) {
            JBUIScale.setUserScaleFactorForTest(ui)
            for (zoom in listOf(34, 35, 36, 69, 70, 71, 124, 125, 126)) {
                var inspected: FrameEdge? = null
                var selected: NodeId? = null
                val canvas = GraphCanvas(scene, {}, { id, edge ->
                    selected = id
                    inspected = edge
                }, {})
                canvas.zoomTo(zoom)
                val scale = JBUIScale.scale(1f) * zoom / 100
                val layout = canvas.graphLayout
                val box = layout.boxes.getValue(pass.node.id)
                val tiles = layout.boxes.getValue(writer.version)
                canvas.setSize((layout.width * scale).roundToInt(), (layout.height * scale).roundToInt())
                canvas.showBuffer(writer, sample)
                fun press(x: Int, y: Int) = canvas.dispatchEvent(MouseEvent(
                    canvas, MouseEvent.MOUSE_PRESSED, 0, 0, (x * scale).roundToInt(), (y * scale).roundToInt(),
                    1, false, MouseEvent.BUTTON1,
                ))
                press(box.right - 20, if (zoom >= 70) output.y else box.centerY)
                assertEquals(if (zoom >= 70) writer.version else pass.node.id, selected)
                assertEquals(if (zoom >= 70) writer else null, inspected, "port at $ui × $zoom%")
                var opened: String? = null
                canvas.openSource = { opened = it.label }
                press(tiles.x + 44, tiles.y + 44)
                assertEquals(writer.version, selected)
                assertEquals(if (zoom >= 70) "tiles" else null, opened, "type at $ui × $zoom%")
                renderRegion(canvas, cards, "ports-${(ui * 100).toInt()}-$zoom", zoom)
            }
        }
    } finally {
        JBUIScale.setUserScaleFactorForTest(original)
    }
}

// The headless IDE only loads the default scheme. Pair each simulated palette with the
// same Slang attributes registered for that editor scheme in plugin.xml.
private fun Islands.withGraphColors(render: () -> Unit) {
    val scheme = EditorColorsManager.getInstance().globalScheme
    val variant = if (this == Islands.LIGHT) "Light" else "Dark"
    val resource = checkNotNull(Islands::class.java.getResource("/colorSchemes/SlangRider$variant.xml"))
    val attributes = JDOMUtil.load(resource).getChildren("option").associate {
        TextAttributesKey.find(it.getAttributeValue("name")) to TextAttributes(checkNotNull(it.getChild("value")))
    }
    val previous = attributes.keys.associateWith { scheme.getAttributes(it, false) }
    try {
        attributes.forEach(scheme::setAttributes)
        withColors(render)
    } finally {
        previous.forEach(scheme::setAttributes)
    }
}

internal fun renderGraphSamples(
    scene: GraphScene, images: Map<ImageRequest, Preview>, buffer: FrameEdge, sample: ByteArray, review: ShaderReviewModel,
) = runInEdtAndWait {
    val target = scene.graph.nodes.values.filterIsInstance<FrameNode.Pass>().single { it.kind == OperationKind.COMPUTE }
    val folder = Path.of("build", "renderdoc", "graph-samples").toAbsolutePath()
    Files.createDirectories(folder)
    val texture = scene.graph.preserved.single { scene.cards.getValue(it.from).title == "HDR color 0" }.from
    val tiles = scene.layout.boxes.getValue(buffer.version)
    val resource = scene.graph.nodes.getValue(buffer.version) as FrameNode.Resource
    val blend = scene.cards.getValue(NodeId.Operation(24))
    val read = blend.inputs.single { it.link.version == buffer.version }
    val write = scene.cards.getValue(target.id).outputs.single()
    Islands.DARK.withGraphColors {
        val branch = scene.cards.keys.filter {
            when (it) {
                is NodeId.Operation -> it.event < 43
                is NodeId.Version -> it.event < 43
            }
        }
        for (zoom in listOf(35, 50, 69, 70, 100, 150)) {
            val canvas = GraphCanvas(scene, {}, { _, _ -> }, {})
            canvas.zoomTo(zoom)
            canvas.setSize(canvas.graphLayout.width * 2, canvas.graphLayout.height * 2)
            canvas.review = review
            canvas.showBuffer(buffer, sample)
            for ((id, card) in scene.inspections.cards) {
                images[card.request]?.let { canvas.showPreview(id, it) }
            }
            renderRegion(canvas, branch, "shader-flow-$zoom", zoom)
        }
    }
    checkScaledPorts(scene, scene.cards.getValue(target.id), buffer, sample)
    val otherReader = scene.cards.values.first { card ->
        card !== blend && card.inputs.any { it.link.version == buffer.version }
    }
    val otherPort = otherReader.inputs.first { it.link.version == buffer.version }
    val traceCanvas = GraphCanvas(scene, {}, { _, _ -> }, {})
    traceCanvas.setSize(JBUIScale.scale(scene.layout.width), JBUIScale.scale(scene.layout.height))
    traceCanvas.showBuffer(buffer, sample)
    traceCanvas.select(buffer.version, read.link)
    renderRegion(traceCanvas, listOf(target.id, buffer.version, blend.node.id), "traced-read")
    val traceColors = GraphPalette(traceCanvas.background, traceCanvas.foreground)
    fun rowPixel(card: Card, y: Int): Int {
        val image = ImageUtil.createImage(
            ScaleContext.createIdentity(), 1.0, 1.0, BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
        )
        val g = image.createGraphics()
        try {
            g.translate(-JBUIScale.scale(card.box.x + 10), -JBUIScale.scale(y))
            traceCanvas.paint(g)
        } finally {
            g.dispose()
        }
        return image.getRGB(0, 0)
    }
    assertEquals(traceColors.normal.highlight.rgb, rowPixel(blend, read.y))
    assertEquals(traceColors.unrelated.surface.rgb, rowPixel(otherReader, otherPort.y))
    traceCanvas.select(buffer.version)
    assertEquals(traceColors.normal.highlight.rgb, rowPixel(otherReader, otherPort.y))
    for (palette in Islands.entries) {
        palette.withGraphColors {
            val canvas = GraphCanvas(scene, {}, { _, _ -> }, {})
            val colors = GraphPalette(canvas.background, canvas.foreground)
            canvas.setSize(JBUIScale.scale(1920), JBUIScale.scale(1360))
            canvas.showBuffer(buffer, sample)
            for ((id, card) in scene.inspections.cards) {
                images[card.request]?.let { canvas.showPreview(id, it) }
            }
            val theme = palette.name.lowercase()
            for (zoom in listOf(25, 50, 75, 100, 150)) {
                canvas.zoomTo(400)
                canvas.locateHistory(target.id)
                canvas.locateHistory(null)
                canvas.zoomTo(zoom)
                val box = canvas.graphLayout.boxes.getValue(target.id)
                val hdr = canvas.graphLayout.boxes.getValue(texture)
                val image = ImageUtil.createImage(
                    ScaleContext.createIdentity(), canvas.width.toDouble(), canvas.height.toDouble(),
                    BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
                )
                val scale = JBUIScale.scale(1f) * zoom / 100
                fun pixel(x: Int, y: Int) = image.getRGB(
                    canvas.width / 2 + ((x - box.x - box.width / 2) * scale).toInt(),
                    canvas.height / 2 + ((y - box.centerY) * scale).toInt(),
                )
                fun render(state: String? = null) {
                    val graphics = image.createGraphics()
                    try {
                        canvas.paint(graphics)
                    } finally {
                        graphics.dispose()
                    }
                    if (state != null) {
                        ImageIO.write(image, "png", folder.resolve("$theme-$state$zoom.png").toFile())
                    }
                    // Same interior samples in every state, including unrelated and connected cards.
                    if (zoom == 50 || zoom == 100) {
                        assertEquals(Color(0x00FF80).rgb, pixel(hdr.x + hdr.width / 2, hdr.centerY), "HDR #43: $state")
                    }
                    if (zoom >= 70) {
                        val tint = tiles.y + resource.fieldCenter(1)
                        val red = (tiles.x + 12 until tiles.right - 12).count { pixel(it, tint) == Color.RED.rgb }
                        assertTrue(red >= 8, "tiles[0].tint: $state at $zoom%")
                    }
                }
                render("")
                // The compute glyph must remain visible in both the compact tile and the header.
                val left = (canvas.width - box.width * scale).toInt() / 2
                val top = (canvas.height - box.height * scale).toInt() / 2
                val width = (box.width * scale).toInt()
                val height = ((if (zoom < 70) box.height else CARD_HEADER) * scale).toInt()
                val pixels = image.getRGB(left, top, width, height, null, 0, width)
                val accent = CardSymbol.COMPUTE.accent.rgb
                val glyph = pixels.count { it == accent }
                assertTrue(glyph >= 12, "$theme at $zoom%: only $glyph compute icon pixels")
                val plain = Color(palette.card).rgb
                if (zoom >= 100 && palette != Islands.HIGH_CONTRAST) {
                    val scheme = EditorColorsManager.getInstance().globalScheme
                    val ink = checkNotNull(scheme.getAttributes(SyntaxColors.TYPE_NAME)?.foregroundColor)
                        .readableOn(colors.normal.surface, colors.normal.secondary)
                    fun hasType(x: Int, y: Int, length: Int) = (y - 9..y + 6).any { row ->
                        (x until x + length).any { col -> pixel(col, row) == ink.rgb }
                    }
                    val settings = scene.cards.getValue(target.id).inputs.single { it.name == "settings" }
                    assertTrue(hasType(box.x + 98, settings.y, 190), "$theme: ConstantBuffer<FillSettings>")
                    assertTrue(hasType(tiles.x + 80, tiles.y + CARD_HEADER + 10, 108), "$theme: RWStructuredBuffer<Tile>")
                }
                if (zoom >= 70) {
                    val middle = pixel(box.x + box.width / 2, box.y + CARD_HEADER / 2)
                    assertEquals(palette == Islands.HIGH_CONTRAST, middle == plain)
                    val corner = pixel(box.x + 10, box.y + 7)
                    assertEquals(palette == Islands.HIGH_CONTRAST, corner == plain)
                    if (palette != Islands.HIGH_CONTRAST) {
                        // The gradient must remain visible halfway across the header at normal reading zoom.
                        val mid = ColorUtil.calculateContrastRatio(Color(middle), Color(plain))
                        val peak = ColorUtil.calculateContrastRatio(Color(corner), Color(plain))
                        assertTrue(mid in 1.20..<peak, "$theme at $zoom%: peak $peak, middle $mid")
                    }
                    assertEquals(plain, pixel(box.x + 25, write.y))
                    assertEquals(plain, pixel(tiles.x + 10, tiles.y + 7))
                } else {
                    val accentVisible = palette != Islands.HIGH_CONTRAST
                    assertEquals(accentVisible, pixel(box.x + 55, box.centerY) != plain)
                }
                if (zoom == 50 || zoom == 100) {
                    // Sample empty space inside the card so text, icons and outlines cannot affect the check.
                    val x = left + width - 5
                    val y = top + (box.height * scale).toInt() - 6
                    val idle = image.getRGB(x, y)
                    assertEquals(Color(palette.card).rgb, idle)
                    canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, x, top + 10, 0, false))
                    render("hover-")
                    val hover = image.getRGB(x, y)
                    assertNotEquals(idle, hover)
                    canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_EXITED, 0, 0, 0, 0, 0, false))
                    render()
                    assertEquals(idle, image.getRGB(x, y))
                    canvas.select(target.id)
                    render("selected-")
                    val selected = image.getRGB(x, y)
                    assertEquals(Color(palette.selection).rgb, selected)
                    if (zoom == 100) assertEquals(selected, pixel(box.x + 10, box.y + 7))
                    assertNotEquals(idle, selected)
                    assertNotEquals(hover, selected)
                    fun focusStrip() = image.getRGB(left, top - JBUIScale.scale(7), width, JBUIScale.scale(5), null, 0, width)
                    val unfocused = focusStrip()
                    val gained = FocusEvent(canvas, FocusEvent.FOCUS_GAINED, false, null, FocusEvent.Cause.TRAVERSAL)
                    canvas.focusListeners.forEach { it.focusGained(gained) }
                    render("focused-")
                    assertFalse(unfocused.contentEquals(focusStrip()))
                    assertEquals(selected, image.getRGB(x, y))
                    canvas.focusListeners.forEach { it.focusLost(FocusEvent(canvas, FocusEvent.FOCUS_LOST)) }
                    render()
                    assertTrue(unfocused.contentEquals(focusStrip()))
                    assertEquals(selected, image.getRGB(x, y))
                    if (zoom == 100) {
                        val readX = canvas.width / 2 + ((blend.box.x + 25 - box.x - box.width / 2) * scale).toInt()
                        val readY = canvas.height / 2 + ((read.y - box.centerY) * scale).toInt()
                        canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, readX, readY, 0, false))
                        render("read-")
                        assertEquals(colors.selected.highlight.rgb, pixel(box.x + 10, write.y))
                        assertEquals(colors.hovered.highlight.rgb, pixel(blend.box.x + 10, read.y))
                        assertEquals(colors.hovered.surface.rgb, pixel(blend.box.x + 10, blend.inputs.first { it != read }.y))
                        canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_EXITED, 0, 0, 0, 0, 0, false))
                        render()
                        assertEquals(selected, pixel(box.x + 10, write.y))
                        canvas.select(buffer.version)
                        render("buffer-")
                        assertEquals(colors.normal.highlight.rgb, pixel(box.x + 10, write.y))
                        assertEquals(colors.normal.highlight.rgb, pixel(blend.box.x + 10, read.y))
                    }
                    canvas.select(texture)
                    render("resource-")
                    canvas.relayout(scene)
                    render()
                    canvas.select(null)
                }
            }
        }
    }
}
