package slanglsp.server

import com.intellij.CommonBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DoNotAskOption
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.NewUiValue
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.nio.file.Path
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import slanglsp.AlertPopup
import slanglsp.SLANG_DISCOVERY_GUIDE
import slanglsp.SlangBundle.message
import slanglsp.discovery.ExecutableLocator
import slanglsp.discovery.importVcpkgSlang
import slanglsp.discovery.managed.SlangPlatform
import slanglsp.discovery.managed.managedSlang
import slanglsp.documentationLink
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
) : AlertPopup(project) {
    private val list = JBList(choices).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = textListCellRenderer { message(it.labelKey) }
        setSelectedValue(selected, false)
        background = alertBackground
    }
    private val settingsLink = ActionLink(message("server.missing.open.settings")).apply {
        horizontalAlignment = SwingConstants.LEADING
        isFocusable = true
        addActionListener { close(NEXT_USER_EXIT_CODE) }
    }
    private val discoveryLink = documentationLink(message("documentation.slang.discovery"), SLANG_DISCOVERY_GUIDE)
    val selectedChoice: MissingDaemonChoice?
        get() = list.selectedValue

    val settingsRequested: Boolean
        get() = exitCode == NEXT_USER_EXIT_CODE

    init {
        title = message("server.missing.title")
        setOKButtonText(CommonBundle.getApplyButtonText())
        val applyButton = initPopup { listOf(list, it, settingsLink, discoveryLink) }
        list.addListSelectionListener { isOKActionEnabled = !list.isSelectionEmpty }
        list.registerKeyboardAction(
            { applyButton.doClick(0) },
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0, true),
            JComponent.WHEN_FOCUSED,
        )
    }

    override fun getPreferredFocusedComponent(): JComponent = list

    override fun createActions(): Array<Action> = arrayOf(okAction)

    override fun createSouthAdditionalPanel(): JPanel = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
        isOpaque = false
        add(settingsLink, BorderLayout.NORTH)
        add(discoveryLink, BorderLayout.SOUTH)
    }

    override fun createCenterPanel(): JComponent {
        val prompt = JBLabel(message("server.missing.message")).apply { labelFor = list }
        val selectionInset = if (NewUiValue.isEnabled()) {
            JBUI.CurrentTheme.Popup.Selection.LEFT_RIGHT_INSET.get()
        } else {
            0
        }

        // Align the selection background with the prompt and retain the row's text padding.
        val selectionInsets = JBUI.insetsTop(8).apply { left = -selectionInset }
        return alertPanel(AllIcons.General.QuestionDialog, prompt, list, selectionInsets)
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
