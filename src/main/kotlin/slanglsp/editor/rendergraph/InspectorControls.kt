package slanglsp.editor.rendergraph

import com.intellij.ide.setToolTipText
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.RenderingHints
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
import slanglsp.SlangBundle.message

internal val inspectorFont get() = JBFont.regular().asPlain()
internal val secondaryFont get() = JBFont.medium().asPlain()

internal fun inspectorCheckBox(label: String, selected: Boolean = false) = JBCheckBox(label, selected).apply {
    font = inspectorFont
}

internal enum class InspectorView(private val key: String) {
    OVERVIEW("graph.overview"),
    IMAGE("graph.image"),
    DATA("graph.bufferData"),
    FIELDS("graph.fields"),
    BINDINGS("graph.bindings"),
    CONNECTIONS("graph.connections"),
    HISTORY("graph.history");

    override fun toString() = message(key)
}

/** Leave the selector mounted when a view changes. Hidden replay panels stop their work. */
internal class InspectorViews : JPanel(BorderLayout()) {
    private val choices = mutableMapOf<InspectorView, Lazy<JComponent>>()
    val selector = ComboBox<InspectorView>()
    private val navigation = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(0, 12, 6, 12)
        add(selector)
    }
    private var content: JComponent? = null

    init {
        getAccessibleContext().accessibleName = message("graph.details")
        selector.accessibleContext.accessibleName = message("graph.inspectorView")
        add(navigation, BorderLayout.NORTH)
        selector.addActionListener {
            val view = selector.selectedItem as? InspectorView ?: return@addActionListener
            mount(view)
        }
    }

    fun reset() {
        content?.let(::remove)
        content = null
        choices.clear()
    }

    fun addView(view: InspectorView, panel: JComponent) {
        choices[view] = lazyOf(panel)
    }

    fun addView(view: InspectorView, create: () -> JComponent) {
        choices[view] = lazy(create)
    }

    fun present(preferred: InspectorView) {
        val available = choices.keys.sorted()
        val view = preferred.takeIf { it in choices } ?: available.first()
        navigation.isVisible = available.size > 1
        selector.model = DefaultComboBoxModel(available.toTypedArray()).apply { selectedItem = view }
        mount(view)
    }

    fun supports(view: InspectorView) = view in choices

    fun display(view: InspectorView) {
        if (supports(view)) selector.selectedItem = view
    }

    private fun mount(view: InspectorView) {
        val panel = choices.getValue(view).value
        if (panel === content) return
        val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val restore = content?.let { focus != null && SwingUtilities.isDescendingFrom(focus, it) } == true
        content?.let(::remove)
        content = panel
        add(panel, BorderLayout.CENTER)
        revalidate()
        repaint()
        if (restore) selector.requestFocusInWindow()
    }
}

internal fun inspectorLink(label: String, tooltip: String? = null, navigate: () -> Unit) =
    ActionLink(label) { navigate() }.apply {
        font = inspectorFont
        if (tooltip != null) setToolTipText(HtmlChunk.text(tooltip))
        accessibleContext.accessibleName = label
    }

internal class SelectionRow(gap: Int = 0, private val inset: Int = 0) : JPanel(BorderLayout(JBUI.scale(gap), 0)) {
    var selected = false

    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (!selected) return
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.color = background
            val arc = JBUI.scale(8)
            val left = JBUI.scale(inset)
            graphics.fillRoundRect(left, 0, width - 2 * left, height, arc, arc)
        } finally {
            graphics.dispose()
        }
    }
}

internal fun connectionLink(label: String, tooltip: String, selected: Boolean, navigate: () -> Unit): JComponent {
    val link = inspectorLink(label, tooltip, navigate)
    if (!selected) return link
    return SelectionRow().apply {
        this.selected = true
        background = selectionSurface
        border = JBUI.Borders.empty(2, 6)
        add(link, BorderLayout.CENTER)
    }
}

internal fun inspectorHeading(title: String) = JBLabel(title).apply {
    font = JBFont.regular().headingFont()
}

internal fun inspectorScroll(content: JComponent? = null) = JBScrollPane().apply {
    border = JBUI.Borders.empty()
    if (content != null) setViewportView(content)
}

internal fun explanation(text: String) = JBTextArea(text).apply {
    isEditable = false
    isOpaque = false
    lineWrap = true
    wrapStyleWord = true
    foreground = neutral
    font = inspectorFont
    border = JBUI.Borders.empty()
    accessibleContext.accessibleName = text
}

internal fun fieldColor(name: String, value: String): JBColor? {
    if (listOf("color", "colour", "tint", "albedo").none { name.contains(it, ignoreCase = true) }) return null
    val channels = value.substringAfterLast('→').split(',').map { it.trim().toFloatOrNull() ?: return null }
    if (channels.size !in 3..4 || channels.any { it !in 0f..1f }) return null
    val rgb = channels.take(3).fold(0) { color, channel -> (color shl 8) or (channel * 255).roundToInt() }
    return JBColor(rgb, rgb)
}

internal fun declarationLabel(line: CodeLine, open: (SourceJump) -> Unit): JComponent {
    val jump = line.jump
    val component = if (jump == null) {
        object : JBLabel(line.text) {
            override fun paintComponent(g: Graphics) {
                paintCode(g, line, false)
            }
        }
    } else {
        object : ActionLink(line.text, { open(jump) }) {
            override fun paintComponent(g: Graphics) {
                paintCode(g, line, model.isRollover || hasFocus())
            }
        }.apply {
            isRolloverEnabled = true
            horizontalAlignment = SwingConstants.LEFT
        }
    }
    return component.apply {
        font = graphCodeFont(JBFont.regular().size2D)
        setToolTipText(HtmlChunk.text(listOfNotNull(line.text, jump?.path).joinToString(" · ")))
        accessibleContext.accessibleName = line.text
    }
}

private fun JComponent.paintCode(graphics: Graphics, line: CodeLine, underline: Boolean) {
    val g = graphics.create() as Graphics2D
    try {
        g.font = font
        val metrics = g.fontMetrics
        val baseline = (height + metrics.ascent - metrics.descent) / 2
        line.paint(g, 0, baseline, width, JBColor.foreground(), parent?.background ?: background, false)
        if (underline) {
            g.color = linkColor
            g.drawLine(0, baseline + 1, minOf(width, metrics.stringWidth(line.text)), baseline + 1)
        }
    } finally {
        g.dispose()
    }
}

internal fun valueSwatch(color: java.awt.Color, value: String) = object : JPanel() {
    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val side = minOf(width, height, JBUI.scale(12))
        val top = minOf(JBUI.scale(2), height - side)
        val arc = JBUI.scale(6)
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.color = color
            graphics.fillRoundRect(0, top, side, side, arc, arc)
            graphics.color = JBColor.border()
            graphics.drawRoundRect(0, top, side - 1, side - 1, arc, arc)
        } finally {
            graphics.dispose()
        }
    }
}.apply {
    preferredSize = JBUI.size(12, 12)
    isOpaque = false
    accessibleContext.accessibleName = value
}

internal fun fieldValue(
    declaration: CodeLine?, name: String, type: String, value: String, offset: Int, open: (SourceJump) -> Unit,
): JComponent {
    val line = declaration ?: CodeLine("$type $name · ${message("graph.reflected")}")
    val swatch = fieldColor(name, value)
    val data = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        add(explanation(value).apply {
            foreground = JBColor.foreground()
            font = graphCodeFont(JBFont.regular().size2D)
            accessibleContext.accessibleName = "$name = $value"
        })
        if (swatch != null) add(valueSwatch(swatch, value), BorderLayout.WEST)
    }
    return JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        add(JBLabel(if (offset >= 0) "+$offset" else "", SwingConstants.RIGHT).apply {
            foreground = neutral
            font = graphCodeFont(JBFont.medium().size2D)
            verticalAlignment = SwingConstants.TOP
            preferredSize = Dimension(getFontMetrics(font).stringWidth("+65535"), preferredSize.height)
        }, BorderLayout.WEST)
        add(JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            add(declarationLabel(line, open), BorderLayout.NORTH)
            add(data)
        })
    }
}

private fun inspectorValue(label: String, value: String) = explanation(value).apply {
    foreground = JBColor.foreground()
    font = graphCodeFont(JBFont.regular().size2D)
    accessibleContext.accessibleName = label
    setToolTipText(HtmlChunk.text(value))
}

internal fun inspectorMetrics(rows: List<Pair<String, String>>) = JPanel(GridBagLayout()).apply {
    for ((label, value) in rows) {
        add(inspectorCaption(label), GridBagConstraints().apply {
            anchor = GridBagConstraints.FIRST_LINE_START
            insets = JBUI.insets(2, 0, 2, 12)
        })
        add(inspectorValue(label, value), GridBagConstraints().apply {
            gridwidth = GridBagConstraints.REMAINDER
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(2, 0)
        })
    }
}

internal fun inspectorNote(title: String, text: String) = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
    add(inspectorHeading(title), BorderLayout.NORTH)
    add(explanation(text))
}

private fun inspectorCaption(text: String) = JBLabel(text).apply {
    font = inspectorFont
    foreground = neutral
}

internal fun inspectorProperty(label: String, value: String, navigate: (() -> Unit)? = null): JComponent {
    val caption = if (navigate == null) inspectorCaption(label)
    else inspectorLink(label, label, navigate)
    return JPanel(BorderLayout(0, JBUI.scale(2))).apply {
        add(caption, BorderLayout.NORTH)
        add(inspectorValue(label, value))
    }
}

private class PropertiesPanel : JPanel(VerticalLayout(JBUI.scale(8))), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getScrollableUnitIncrement(rect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(rect: Rectangle, orientation: Int, direction: Int) = rect.height
}

internal fun inspectorProperties(build: JPanel.() -> Unit): JPanel = PropertiesPanel().apply(build)

internal fun inspectorSection(
    title: String, expanded: MutableSet<String>, key: String = title, create: () -> JComponent,
): JComponent {
    val section = JPanel(BorderLayout(0, JBUI.scale(6)))
    val content by lazy(create)
    val toggle = ActionLink(title).apply {
        font = inspectorFont
        icon = disclosureIcon(key in expanded)
    }
    toggle.addActionListener {
        if (expanded.remove(key)) {
            section.remove(content)
        } else {
            expanded.add(key)
            section.add(content, BorderLayout.CENTER)
        }
        toggle.icon = disclosureIcon(key in expanded)
        section.revalidate()
        section.repaint()
    }
    section.add(toggle, BorderLayout.NORTH)
    if (key in expanded) section.add(content, BorderLayout.CENTER)
    return section
}
