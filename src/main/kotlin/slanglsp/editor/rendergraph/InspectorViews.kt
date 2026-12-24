package slanglsp.editor.rendergraph

import com.intellij.openapi.ui.ComboBox
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.KeyboardFocusManager
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import org.jetbrains.annotations.TestOnly
import slanglsp.SlangBundle.message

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

    @TestOnly
    fun isCreated(view: InspectorView) = choices.getValue(view).isInitialized()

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
