package slanglsp.server

import com.intellij.CommonBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.DoNotAskOption
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.ListFocusTraversalPolicy
import com.intellij.ui.NewUiValue
import com.intellij.ui.PopupBorder
import com.intellij.ui.WindowRoundedCornersManager
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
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
import java.awt.LayoutManager
import java.awt.event.KeyEvent
import java.nio.file.Path
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRootPane
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import slanglsp.SlangBundle.message
import slanglsp.discovery.ExecutableLocator
import slanglsp.discovery.importVcpkgSlang
import slanglsp.discovery.managed.SlangPlatform
import slanglsp.discovery.managed.managedSlang
import slanglsp.settings.project.SettingsConfigurable

private enum class MissingDaemonChoice(val labelKey: String, val descriptionKey: String) {
    VCPKG("server.missing.vcpkg", "server.missing.vcpkg.confirm"),
    BUNDLED("server.missing.bundled", "server.missing.bundled.confirm"),
    EXTERNAL("server.missing.external", "server.missing.external.confirm"),
}

private fun missingDaemonChoices(hasVcpkg: Boolean): List<MissingDaemonChoice> = buildList {
    if (hasVcpkg) {
        add(MissingDaemonChoice.VCPKG)
    }
    if (SlangPlatform.current() != null) {
        add(MissingDaemonChoice.BUNDLED)
    }
    add(MissingDaemonChoice.EXTERNAL)
}

internal fun showMissingDaemonPopup(project: Project, manifest: Path? = null) {
    val choices = missingDaemonChoices(manifest != null)
    var choice = choices.first()
    while (!project.isDisposed) {
        val selection = MissingDaemonChoiceDialog(project, choices, choice)
        selection.show()
        if (project.isDisposed) {
            return
        }
        if (selection.settingsRequested) {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, SettingsConfigurable::class.java)
            return
        }
        if (!selection.isOK) {
            return
        }
        choice = selection.selectedChoice ?: return

        when (confirmMissingDaemonChoice(project, choice)) {
            0 -> {
                recoverMissingDaemon(project, manifest, choice)
                return
            }
            1 -> continue
            else -> return
        }
    }
}

private fun confirmMissingDaemonChoice(project: Project, choice: MissingDaemonChoice): Int =
    Messages.showIdeaMessageDialog(
        project,
        message(choice.descriptionKey),
        message(choice.labelKey),
        arrayOf(CommonBundle.getApplyButtonText(), message("server.missing.back")),
        0,
        Messages.getQuestionIcon(),
        null as DoNotAskOption?,
    )

private class MissingDaemonChoiceDialog(
    project: Project,
    choices: List<MissingDaemonChoice>,
    selected: MissingDaemonChoice,
) : DialogWrapper(project, null, false, IdeModalityType.IDE, false, false) {
    private val alertBackground = JBColor.namedColor("AlertDialog.background", JBColor.PanelBackground)
    private val list = JBList(choices).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = textListCellRenderer { message(it.labelKey) }
        setSelectedValue(selected, false)
        background = alertBackground
    }
    private val settingsLink = ActionLink(message("server.missing.open.settings")).apply {
        isFocusable = true
        addActionListener { close(NEXT_USER_EXIT_CODE) }
    }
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

    val selectedChoice: MissingDaemonChoice?
        get() = list.selectedValue

    val settingsRequested: Boolean
        get() = exitCode == NEXT_USER_EXIT_CODE

    init {
        title = message("server.missing.title")
        setOKButtonText(CommonBundle.getApplyButtonText())
        isResizable = false
        init()

        val applyButton = checkNotNull(getButton(okAction))
        applyButton.isFocusable = true
        list.addListSelectionListener { isOKActionEnabled = !list.isSelectionEmpty }
        list.registerKeyboardAction(
            { applyButton.doClick(0) },
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0, true),
            JComponent.WHEN_FOCUSED,
        )
        rootPane?.let { pane ->
            setUndecorated(true)
            pane.windowDecorationStyle = JRootPane.NONE
            pane.border = PopupBorder.Factory.create(true, true)
            closeButton?.let { pane.contentPane.add(it, 0) }
            pane.defaultButton = applyButton
            window?.focusTraversalPolicy = ListFocusTraversalPolicy(listOfNotNull(list, applyButton, settingsLink, closeButton))
            WindowRoundedCornersManager.configure(this)
            UIUtil.uiTraverser(pane).traverse().consumeEach {
                if (JBColor.PanelBackground == it.background) {
                    it.background = alertBackground
                }
            }
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = list

    override fun createActions(): Array<Action> = arrayOf(okAction)

    override fun createSouthAdditionalPanel(): JPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(settingsLink, BorderLayout.CENTER)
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

    override fun createCenterPanel(): JComponent {
        @Suppress("DialogTitleCapitalization") // This label displays the dialog title.
        val header = JBLabel(title).apply { font = JBFont.h4() }
        val prompt = JBLabel(message("server.missing.message")).apply { labelFor = list }
        val selectionInset = if (NewUiValue.isEnabled()) {
            JBUI.CurrentTheme.Popup.Selection.LEFT_RIGHT_INSET.get()
        } else {
            0
        }

        val textColumn = GridBag()
            .setColumn(1)
            .setDefaultFill(GridBagConstraints.HORIZONTAL)
            .setDefaultWeightX(1.0)
        return JPanel(GridBagLayout()).apply {
            add(
                JBLabel(AllIcons.General.QuestionDialog),
                GridBag().nextLine().next().anchor(GridBagConstraints.FIRST_LINE_START).insetRight(12),
            )
            add(header, textColumn.setLine(0).reset())
            add(prompt, textColumn.setLine(1).reset().insetTop(8))
            // Align the selection background with the prompt and retain the row's text padding.
            add(list, textColumn.setLine(2).reset().apply {
                insets = JBUI.insetsTop(8).apply { left = -selectionInset }
            })
            add(createSouthPanel(), textColumn.setLine(3).reset().insetTop(8))
        }
    }
}

private fun recoverMissingDaemon(project: Project, manifest: Path?, choice: MissingDaemonChoice) {
    if (project.isDisposed) {
        return
    }

    when (choice) {
        MissingDaemonChoice.VCPKG -> importVcpkgSlang(project, checkNotNull(manifest))
        MissingDaemonChoice.BUNDLED -> managedSlang()?.install(project)
        MissingDaemonChoice.EXTERNAL -> chooseExternalSlang(project)
    }
}

private fun chooseExternalSlang(project: Project) {
    val descriptor = object : FileChooserDescriptor(FileChooserDescriptorFactory.createSingleFolderDescriptor()) {
        override fun validateSelectedFiles(files: Array<out VirtualFile>) {
            val folder = files.singleOrNull()?.takeIf { it.isInLocalFileSystem }
            val executable = folder?.toNioPath()?.resolve(ExecutableLocator.slangdName)
            require(executable != null && ExecutableLocator.isExecutable(executable)) {
                message("server.missing.external.invalid", ExecutableLocator.slangdName)
            }
        }
    }.withTitle(message("settings.slangd.browse"))
    val directory = FileChooser.chooseFile(descriptor, project, null) ?: return
    if (!project.isDisposed) {
        ServerConnection.setDefaultExternalDirectory(project, directory.path)
    }
}
