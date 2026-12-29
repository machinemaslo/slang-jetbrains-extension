package slanglsp.renderdoc

import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.UIManager
import org.junit.jupiter.api.Assertions.assertTrue

// Painter inputs from themes/islands in IU-263.8311.190. Swing controls still use the headless LAF.
internal enum class Islands(
    val panel: Int, val text: Int, private val muted: Int, val selection: Int, private val link: Int,
    private val focus: Int, private val border: Int, private val separator: Int,
) {
    LIGHT(0xF7F8F9, 0x000000, 0x5F6269, 0xE3EBFE, 0x2F5EB9, 0x3871E1, 0xD1D3D9, 0xE9EAEE),
    DARK(0x191A1C, 0xD1D3D9, 0x9FA2A8, 0x233558, 0x71A1FE, 0x3871E1, 0x40434A, 0x33353B),
    HIGH_CONTRAST(0x000000, 0xFFFFFF, 0xE0861F, 0x2121A6, 0xD2F53C, 0x1AEBFF, 0xC4C4C4, 0xC4C4C4);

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

internal fun renderPanel(panel: JComponent, name: String, width: Int, height: Int) {
    // addNotify starts the real visibility observers, but there is no native window for
    // the JDK accessibility bridge to query when the caret or component moves.
    if (panel.isShowing && javax.swing.SwingUtilities.getWindowAncestor(panel) == null) {
        for (area in UIUtil.findComponentsOfType(panel, javax.swing.text.JTextComponent::class.java)) {
            area.caretListeners.filter { it === area.accessibleContext }.forEach(area::removeCaretListener)
            area.componentListeners.filter { it.javaClass.enclosingClass?.isInstance(area.accessibleContext) == true }
                .forEach(area::removeComponentListener)
        }
    }
    val folder = Path.of("build", "renderdoc", "editor-samples").toAbsolutePath()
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
    assertTrue(colors.asSequence().distinct().take(6).count() == 6, "Empty panel: $name")
}
