package slanglsp.renderdoc

import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JComponent
import org.junit.jupiter.api.Assertions.assertTrue
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind

internal fun renderSidebar(panel: JComponent, name: String, width: Int = 320, height: Int = 480) {
    // addNotify starts the real visibility observers, but there is no native window for
    // the JDK accessibility bridge to query when the caret or component moves.
    if (panel.isShowing && javax.swing.SwingUtilities.getWindowAncestor(panel) == null) {
        for (area in com.intellij.util.ui.UIUtil.findComponentsOfType(panel, javax.swing.text.JTextComponent::class.java)) {
            area.caretListeners.filter { it === area.accessibleContext }.forEach(area::removeCaretListener)
            area.componentListeners.filter { it.javaClass.enclosingClass?.isInstance(area.accessibleContext) == true }
                .forEach(area::removeComponentListener)
        }
    }
    // The headless Metal disclosure icon dereferences a null component in the IDE tree painter.
    val trees = com.intellij.util.ui.UIUtil.findComponentsOfType(panel, javax.swing.JTree::class.java)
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

/** Export a graph region at actual size, retaining the canvas's original logical coordinates. */
internal fun renderRegion(canvas: GraphCanvas, scene: GraphScene, ids: Collection<NodeId>, name: String) {
    val boxes = ids.map(scene.layout.boxes::getValue)
    val scale = JBUIScale.scale(1f)
    val x = boxes.minOf { it.x } - 16
    val y = boxes.minOf { it.y } - 24
    val width = ((boxes.maxOf { it.right } + 16 - x) * scale).toInt()
    val height = ((boxes.maxOf { it.bottom } + 24 - y) * scale).toInt()
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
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

/** Exercise the real canvas and preview path with light and dark panel colors. */
internal fun renderGraphSamples(scene: GraphScene, images: Map<ImageRequest, Preview>) = runInEdtAndWait {
    val target = scene.graph.nodes.values.filterIsInstance<FrameNode.Pass>().single { it.kind == OperationKind.COMPUTE }
    val box = scene.layout.boxes.getValue(target.id)
    val folder = Path.of("build", "renderdoc", "graph-samples").toAbsolutePath()
    Files.createDirectories(folder)
    val original = !JBColor.isBright()
    try {
        for (dark in listOf(false, true)) {
            JBColor.setDark(dark)
            val canvas = GraphCanvas(scene, {}, { _, _ -> }, {})
            canvas.setSize(1180, 760)
            for ((id, card) in scene.inspections.cards) {
                images[card.request]?.let { canvas.showPreview(id, it) }
            }
            canvas.background = Color(if (dark) 0x1E1F22 else 0xF7F8FA)
            canvas.foreground = Color(if (dark) 0xDFE1E5 else 0x1E1F22)
            val theme = if (dark) "dark" else "light"
            for (zoom in listOf(25, 50, 75, 100, 150)) {
                canvas.zoomTo(400)
                canvas.locateHistory(target.id)
                canvas.locateHistory(null)
                canvas.zoomTo(zoom)
                val image = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_RGB)
                val graphics = image.createGraphics()
                try {
                    canvas.paint(graphics)
                } finally {
                    graphics.dispose()
                }
                ImageIO.write(image, "png", folder.resolve("$theme-$zoom.png").toFile())
                // The compute glyph must remain visible in both the compact tile and the header.
                val scale = JBUIScale.scale(1f) * zoom / 100
                val left = (canvas.width - box.width * scale).toInt() / 2
                val top = (canvas.height - box.height * scale).toInt() / 2
                val width = (box.width * scale).toInt()
                val height = ((if (zoom < 70) box.height else 32) * scale).toInt()
                val pixels = image.getRGB(left, top, width, height, null, 0, width)
                val glyph = pixels.count {
                    val color = Color(it)
                    color.blue - color.green > 55 && color.red > color.green
                }
                assertTrue(glyph >= 12, "$theme at $zoom%: only $glyph compute icon pixels")
            }
        }
    } finally {
        JBColor.setDark(original)
    }
}
