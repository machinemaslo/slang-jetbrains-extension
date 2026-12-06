package slanglsp

import com.intellij.CommonBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.ListFocusTraversalPolicy
import com.intellij.ui.PopupBorder
import com.intellij.ui.WindowRoundedCornersManager
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.GridBag
import com.intellij.util.ui.JBDimension
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Graphics
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.LayoutManager
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRootPane

internal abstract class AlertPopup(project: Project) :
    DialogWrapper(project, null, false, IdeModalityType.IDE, false, false) {
    protected val alertBackground = JBColor.namedColor("AlertDialog.background", JBColor.PanelBackground)

    private val closeButton = if (SystemInfo.isMac) {
        null
    } else {
        val closeText = UIUtil.removeMnemonic(CommonBundle.getCloseButtonText())
        object : InplaceButton(IconButton(closeText, AllIcons.Windows.CloseActive, null, null), {
            doCancelAction()
        }) {
            override fun paintHover(graphics: Graphics) {
                paintHover(graphics, false)
            }
        }.apply {
            preferredSize = JBDimension(22, 22)
            accessibleContext.accessibleName = closeText
        }
    }

    protected fun initPopup(focusOrder: ((JButton) -> List<JComponent>)? = null): JButton {
        isResizable = false
        init()

        val primaryButton = checkNotNull(getButton(okAction))
        primaryButton.isFocusable = true
        rootPane?.let { pane ->
            setUndecorated(true)
            pane.windowDecorationStyle = JRootPane.NONE
            pane.border = PopupBorder.Factory.create(true, true)
            closeButton?.let { pane.contentPane.add(it, 0) }
            pane.defaultButton = primaryButton
            if (focusOrder != null) {
                window?.focusTraversalPolicy = ListFocusTraversalPolicy(focusOrder(primaryButton) + listOfNotNull(closeButton))
            }
            WindowRoundedCornersManager.configure(this)
            UIUtil.uiTraverser(pane).traverse().consumeEach {
                if (JBColor.PanelBackground == it.background) {
                    it.background = alertBackground
                }
            }
        }
        return primaryButton
    }

    protected fun alertPanel(
        icon: Icon,
        prompt: JBLabel,
        content: JComponent? = null,
        contentInsets: Insets = JBUI.insetsTop(8),
    ): JComponent {
        @Suppress("DialogTitleCapitalization") // This label displays the dialog title.
        val header = JBLabel(title).apply { font = JBFont.h4() }
        val textColumn = GridBag()
            .setColumn(1)
            .setDefaultFill(GridBagConstraints.HORIZONTAL)
            .setDefaultWeightX(1.0)

        return JPanel(GridBagLayout()).apply {
            add(
                JBLabel(icon),
                GridBag().nextLine().next().anchor(GridBagConstraints.FIRST_LINE_START).insetRight(12),
            )
            add(header, textColumn.setLine(0).reset())
            add(prompt, textColumn.setLine(1).reset().insetTop(8))
            if (content != null) {
                add(content, textColumn.setLine(2).reset().apply { insets = contentInsets })
            }
            add(createSouthPanel(), textColumn.setLine(3).reset().insetTop(8))
        }
    }

    override fun createContentPaneBorder() = JBUI.Borders.empty(20)

    override fun createRootLayout(): LayoutManager = object : BorderLayout() {
        override fun addLayoutComponent(component: Component, constraints: Any?) {
            if (component !== closeButton) {
                super.addLayoutComponent(component, constraints)
            }
        }

        override fun layoutContainer(target: Container) {
            super.layoutContainer(target)
            val button = closeButton ?: return
            val cornerOffset = JBUI.scale(24)
            val size = button.preferredSize
            button.setBounds(target.width - cornerOffset, cornerOffset - size.height, size.width, size.height)
        }
    }
}
