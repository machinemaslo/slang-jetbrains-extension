package slanglsp.editor.rendergraph

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.RightAlignedToolbarAction
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.actionSystem.toolbarLayout.ToolbarLayoutStrategy
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import kotlinx.coroutines.flow.MutableStateFlow
import slanglsp.SlangBundle.message
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.GraphView

internal class GraphToolbar(
    target: JComponent,
    editors: GraphEditors,
    options: MutableStateFlow<GraphView>,
    private val canvas: () -> GraphCanvas?,
    events: () -> Unit,
) {
    private var percent = 100
    private var hasEvents = false
    var thumbnails = true
        private set

    private val actions = DefaultActionGroup().apply {
        add(Choice(message("graph.mode"), { message("graph.mode.${options.value.mode}") }) {
            for (mode in GraphMode.entries) {
                add(DumbAwareAction.create(message("graph.mode.$mode")) {
                    options.value = options.value.copy(mode = mode)
                })
            }
        })
        addSeparator()
        add(button(message("graph.zoomOut"), AllIcons.General.ZoomOut) { canvas()?.zoom(1 / 1.2) })
        add(Choice(message("graph.zoom"), { "$percent%" }, { canvas() != null }) {
            for (zoom in listOf(25, 50, 75, 100, 125, 150, 200)) {
                val label = if (zoom == 100) "100% (${message("graph.actual")})" else "$zoom%"
                add(DumbAwareAction.create(label) { canvas()?.zoomTo(zoom) })
            }
        })
        add(button(message("graph.zoomIn"), AllIcons.General.ZoomIn) { canvas()?.zoom(1.2) })
        add(button(message("graph.fit"), AllIcons.General.FitContent) { canvas()?.fit() })
        addSeparator()
        fun issue(step: Int) = button(
            message(if (step > 0) "graph.nextIssue" else "graph.previousIssue"),
            if (step > 0) AllIcons.Actions.NextOccurence else AllIcons.Actions.PreviousOccurence,
            { !canvas()?.review?.notes.isNullOrEmpty() },
        ) { canvas()?.moveIssue(step) }
        add(issue(-1))
        add(issue(1))
        add(toggle(message("graph.thumbnails"), AllIcons.Actions.ViewAsImage, { thumbnails }) {
            thumbnails = it
            canvas()?.thumbnails = it
        })
        add(toggle(message("graph.details"), AllIcons.Actions.PreviewDetails, { editors.inspectorVisible }) {
            editors.setInspectorVisible(it)
        })
        add(MoreActions().apply {
            add(button(message("graph.events"), AllIcons.Actions.ShowAsTree, { hasEvents }) { events() })
            add(button(message("gpu.project"), AllIcons.Actions.ProjectDirectory, { true }) { editors.show() })
            addSeparator()
            add(button(message("graph.legend"), AllIcons.General.ContextHelp, { true }) { event ->
                JBPopupFactory.getInstance().createComponentPopupBuilder(legend(), null)
                    .setTitle(message("graph.legend"))
                    .createPopup()
                    .showInBestPositionFor(event.dataContext)
            })
        })
    }

    private val toolbar = ActionManager.getInstance().createActionToolbar("Slang.RenderGraph", actions, true).apply {
        targetComponent = target
        layoutStrategy = ToolbarLayoutStrategy.AUTOLAYOUT_STRATEGY
    }
    val component get() = toolbar.component

    fun reset(available: Boolean) {
        hasEvents = available
        percent = 100
        refresh()
    }

    fun zoomChanged(value: Int) {
        if (value == percent) return
        percent = value
        refresh()
    }

    fun refresh() {
        toolbar.updateActionsAsync()
    }

    private fun button(
        title: String,
        icon: Icon,
        enabled: () -> Boolean = { canvas() != null },
        perform: (AnActionEvent) -> Unit,
    ) = object : DumbAwareAction(title, title, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled()
        }

        override fun actionPerformed(e: AnActionEvent) = perform(e)
    }

    private fun toggle(title: String, icon: Icon, selected: () -> Boolean, change: (Boolean) -> Unit) =
        object : DumbAwareToggleAction(title, title, icon), RightAlignedToolbarAction {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = selected()
            override fun setSelected(e: AnActionEvent, state: Boolean) = change(state)
        }
}

private class MoreActions : DefaultActionGroup(message("graph.moreActions"), true), DumbAware, RightAlignedToolbarAction {
    init {
        templatePresentation.icon = AllIcons.Actions.More
    }
}

private class Choice(
    title: String,
    private val current: () -> String,
    private val enabled: () -> Boolean = { true },
    private val choices: DefaultActionGroup.() -> Unit,
) : ComboBoxAction(), DumbAware {
    init {
        templatePresentation.text = current()
        templatePresentation.description = title
        setPopupTitle(title)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.text = current()
        e.presentation.isEnabled = enabled()
    }

    override fun createPopupActionGroup(button: JComponent, context: DataContext) = DefaultActionGroup().apply(choices)
}

private fun legend() = JPanel(GridLayout(0, 1, 0, JBUI.scale(6))).apply {
    border = JBUI.Borders.empty(8, 12)
    for (level in listOf(Confidence.VERIFIED, Confidence.PROBABLE, null)) {
        add(JBLabel(confidenceLabel(level)).apply { icon = LineIcon(level) })
    }
    add(JBLabel(message("graph.preserved")).apply { icon = LineIcon(null, preserved = true) })
    for (category in ReviewCategory.entries) {
        add(JBLabel(message(category.key)).apply { icon = category })
    }
}

private class LineIcon(private val level: Confidence?, private val preserved: Boolean = false) : Icon {
    override fun getIconWidth() = JBUI.scale(32)
    override fun getIconHeight() = JBUI.scale(12)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val line = g.create() as Graphics2D
        try {
            line.translate(x, y)
            line.scale(iconWidth / 32.0, iconHeight / 12.0)
            line.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val palette = GraphPalette(c?.background ?: JBColor.PanelBackground, c?.foreground ?: JBColor.foreground())
            line.color = if (preserved) palette.preserved else palette.connection
            line.stroke = if (preserved) GraphStrokes(1.0).preserved else EdgeStrokes(1.4f).forLevel(level)
            line.drawLine(1, 6, 31, 6)
        } finally {
            line.dispose()
        }
    }
}
