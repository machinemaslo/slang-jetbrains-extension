package slanglsp.settings.project

import com.intellij.ide.setToolTipText
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBList
import com.intellij.ui.components.textFieldWithBrowseButton
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_SHORT
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.LabelPosition
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import slanglsp.CPP_REFLECTION_GUIDE
import slanglsp.SLANG_DISCOVERY_GUIDE
import slanglsp.SlangBundle.message
import slanglsp.discovery.ExecutableLocator.Executable
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.discovery.VcpkgDiscoveryService
import slanglsp.discovery.managed.SlangVersion
import slanglsp.discovery.managed.managedSlang
import slanglsp.discovery.managed.managedSlangUpdateChanged
import slanglsp.discovery.managed.managedVersion
import slanglsp.documentationLink
import slanglsp.editor.navigation.cpp.ReflectionHeaderSetup
import slanglsp.reflection.supportsCppReflection
import slanglsp.server.ServerConnection
import slanglsp.server.nativeclient.activeSlangServer
import slanglsp.server.nativeclient.restartSlangClient
import slanglsp.server.nativeclient.serverStatusChanged
import slanglsp.settings.ExternalSlangSettings

internal class SettingsPanel(private val project: Project) {
    private val config = ProjectSettings.getInstance(project)
    private val externalSlang = ExternalSlangSettings.getInstance()
    private val managed = managedSlang()
    private val lifetime = Disposer.newCheckedDisposable("Slang project settings")
    private var edited = ProjectSettings.State()
    private var originalDefaultDirectory = ""
    private lateinit var defaultDirectoryField: TextFieldWithBrowseButton
    private lateinit var projectOverrideRow: Row
    private val sources = CollectionListModel<Source>()
    private lateinit var activeServer: JLabel
    private lateinit var updateButton: Cell<JButton>
    private lateinit var updateMessage: Cell<JLabel>
    private var checkedServer: Executable? = null
    private var checkResult: Result<SlangVersion?>? = null
    private var pendingCheck: Any? = null

    val rootPanel = panel {
        row(message("settings.server.active")) {
            activeServer = label("").gap(RightGap.SMALL).component
            updateButton = button(message("settings.server.update.check")) { checkOrUpdate() }.visible(false)
            updateMessage = label("").visible(false)
        }.layout(RowLayout.INDEPENDENT)
        row {
            val list = JBList(sources).apply {
                selectionMode = ListSelectionModel.SINGLE_SELECTION
                cellRenderer = textListCellRenderer { source: Source? ->
                    when (source) {
                        Source.CONFIGURED -> message("settings.server.priority.external")
                        Source.VCPKG -> message("settings.server.priority.vcpkg")
                        Source.PATH -> message("settings.server.priority.path")
                        Source.BUNDLED -> message("settings.server.priority.managed")
                        null -> null
                    }
                }
            }
            val priority = ToolbarDecorator.createDecorator(list, sources)
                .disableAddAction()
                .disableRemoveAction()
                .setVisibleRowCount(Source.entries.size)
                .createPanel()
            cell(priority).align(AlignX.FILL).resizableColumn()
                .label(message("settings.server.priority"), LabelPosition.TOP)
        }
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
            .withTitle(message("settings.slangd.browse"))
        row(message("settings.slangd.directory")) {
            defaultDirectoryField = directoryField(descriptor)
                .comment(message("settings.slangd.directory.default"))
                .resizableColumn()
                .align(AlignX.FILL)
                .component
        }
        projectOverrideRow = row(message("settings.slangd.directory.override")) {
            directoryField(descriptor)
                .bindText({ edited.explicitSlangdLocation }, { edited.explicitSlangdLocation = it.trim() })
                .comment(message("settings.slangd.directory.override.help"))
                .resizableColumn()
                .align(AlignX.FILL)
        }.visible(false)

        row {
            cell(documentationLink(message("documentation.slang.discovery"), SLANG_DISCOVERY_GUIDE))
        }

        if (supportsCppReflection() && project.basePath != null) {
            group(message("cpp.usages.header.title")) {
                row {
                    button(message("action.Slang.ManageReflectionHelper.text")) {
                        ReflectionHeaderSetup.open(project)
                    }.gap(RightGap.SMALL)
                    cell(documentationLink(message("documentation.cpp.reflection"), CPP_REFLECTION_GUIDE))
                }
            }
        }

        onIsModified {
            sources.items != edited.serverSourceOrder || defaultDirectoryField.text.trim() != originalDefaultDirectory
        }
    }

    init {
        project.messageBus.connect(lifetime).subscribe(serverStatusChanged, Runnable {
            SwingUtilities.invokeLater {
                if (!project.isDisposed && !lifetime.isDisposed) {
                    refreshServerStatus()
                }
            }
        })
        ApplicationManager.getApplication().messageBus.connect(lifetime).subscribe(managedSlangUpdateChanged, Runnable {
            SwingUtilities.invokeLater {
                if (!project.isDisposed && !lifetime.isDisposed) {
                    refreshUpdateButton()
                }
            }
        })
    }

    @Throws(ConfigurationException::class)
    fun apply() {
        val directory = defaultDirectoryField.text.trim()
        val defaultChanged = directory != originalDefaultDirectory
        if (defaultChanged && directory.isNotEmpty() && !isAbsoluteDirectory(directory)) {
            throw ConfigurationException(message("settings.slangd.directory.absolute"))
        }

        val originalOverride = edited.explicitSlangdLocation
        rootPanel.apply()
        val previous = config.getState()
        val orderChanged = sources.items != edited.serverSourceOrder
        val overrideChanged = originalOverride != edited.explicitSlangdLocation
        val next = previous.copy(
            explicitSlangdLocation = if (overrideChanged) edited.explicitSlangdLocation else previous.explicitSlangdLocation,
            serverSourceOrder = if (orderChanged) sources.items.toList() else previous.serverSourceOrder,
            useLocalVcpkgSlangd = orderChanged || previous.useLocalVcpkgSlangd,
        )
        val projectChanged = next != previous
        if (projectChanged) {
            config.setState(next)
            project.service<VcpkgDiscoveryService>().invalidate()
        }
        if (defaultChanged) {
            ServerConnection.setDefaultExternalDirectory(project, directory)
        } else if (projectChanged) {
            restartSlangClient(project)
        }
        reset()
    }

    fun reset() {
        edited = config.getState()
        originalDefaultDirectory = externalSlang.directory
        defaultDirectoryField.text = originalDefaultDirectory
        projectOverrideRow.visible(edited.explicitSlangdLocation.isNotBlank())
        sources.replaceAll(edited.serverSourceOrder)
        rootPanel.reset()
        refreshServerStatus()
    }

    val isModified: Boolean
        get() = rootPanel.isModified()

    private fun Row.directoryField(descriptor: FileChooserDescriptor): Cell<TextFieldWithBrowseButton> =
        cell(textFieldWithBrowseButton(project, descriptor)).applyToComponent {
            isOpaque = false
            textField.isOpaque = false
        }.columns(COLUMNS_SHORT)

    private fun isAbsoluteDirectory(directory: String): Boolean = try {
        Path.of(directory).isAbsolute
    } catch (_: InvalidPathException) {
        false
    }

    private fun refreshServerStatus() {
        val server = activeSlangServer(project)
        val running = server?.executable?.takeIf { it.source == Source.BUNDLED }
        if (checkedServer != running) {
            checkedServer = running
            checkResult = null
            pendingCheck = null
        }
        activeServer.text = if (server == null) {
            message("settings.server.not.running")
        } else {
            val managedVersion = server.executable.managedVersion()
            val source = when (server.executable.source) {
                Source.CONFIGURED -> message("settings.server.source.configured")
                Source.VCPKG -> message("settings.server.source.vcpkg")
                Source.PATH -> message("settings.server.source.path")
                Source.BUNDLED -> message("settings.server.source.managed")
            }
            when {
                managedVersion != null -> message("settings.server.running.managed", managedVersion.text)
                server.version != null -> message("settings.server.running.version", server.version, source)
                else -> message("settings.server.running", source)
            }
        }
        refreshUpdateButton()
    }

    private fun refreshUpdateButton() {
        val active = checkedServer != null && managed != null
        val version = checkResult?.getOrNull()
        val upToDate = checkResult?.isSuccess == true && version == null
        val failed = checkResult?.isFailure == true
        val checkingForUpdate = pendingCheck != null
        updateButton.visible(active && !upToDate).enabled(!checkingForUpdate && managed?.isUpdating == false)
        updateButton.component.text = when {
            checkingForUpdate -> message("settings.server.update.checking")
            version != null -> message("settings.server.update.install")
            else -> message("settings.server.update.check")
        }
        updateButton.component.setToolTipText(version?.let { HtmlChunk.text(message("server.managed.update.tooltip", it.text)) })
        updateMessage.visible(active && (upToDate || failed))
        updateMessage.component.text = when {
            upToDate -> message("settings.server.update.current")
            failed -> message("settings.server.update.check.failed")
            else -> ""
        }
    }

    private fun checkOrUpdate() {
        val service = managed ?: return
        val running = checkedServer ?: return
        if (activeSlangServer(project)?.executable != running) {
            refreshServerStatus()
            return
        }
        checkResult?.getOrNull()?.let { version ->
            service.update(version, project)
            return
        }
        checkResult = null
        val request = Any()
        pendingCheck = request
        refreshUpdateButton()
        service.checkForUpdate(project, running) { result ->
            if (!lifetime.isDisposed && pendingCheck === request) {
                checkResult = result
                pendingCheck = null
                refreshUpdateButton()
            }
        }
    }

    fun dispose() {
        Disposer.dispose(lifetime)
    }
}
