package slanglsp.settings.project

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.setToolTipText
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.io.IOException
import java.nio.file.Path
import java.text.DateFormat
import java.util.Date
import javax.swing.DefaultListModel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.table.AbstractTableModel
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.discovery.ExecutableFinder
import slanglsp.editor.actions.renderdoc.CaptureImportTasks
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.renderdoc.CaptureAnalysis
import slanglsp.renderdoc.CaptureLocations
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.CaptureStatus
import slanglsp.renderdoc.Failure
import slanglsp.renderdoc.GpuPreferences
import slanglsp.renderdoc.RenderDocException
import slanglsp.renderdoc.RenderDocRuntime

@Service(Service.Level.PROJECT)
internal class GpuSettingsTasks(private val project: Project, val scope: CoroutineScope) {
    fun configure(clear: Boolean) {
        scope.launch {
            try {
                service<CaptureAnalysis>().configure(clear)
                if (clear) {
                    for (open in ProjectManager.getInstance().openProjects) {
                        val registry = open.getServiceIfCreated(CaptureRegistry::class.java) ?: continue
                        for (path in registry.state.captures.keys) registry.mark(path, CaptureStatus.STALE)
                        registry.changes.update { it + 1 }
                    }
                }
            } catch (_: IOException) {
                withContext(Dispatchers.EDT) {
                    com.intellij.openapi.ui.Messages.showErrorDialog(
                        project, message("renderdoc.import.io"), message("gpu.title"),
                    )
                }
            }
        }
    }
}

private class CaptureTable : AbstractTableModel() {
    private val columns = listOf("capture", "app", "date", "api", "matches", "verifiedCount", "status", "run")
    var rows = emptyList<List<String>>()
    override fun getColumnName(column: Int) = message("gpu.${columns[column]}")
    override fun getColumnCount() = columns.size
    override fun getRowCount() = rows.size
    override fun getValueAt(rowIndex: Int, columnIndex: Int) = rows[rowIndex][columnIndex]
}

internal class GpuConfigurable(private val project: Project) : SearchableConfigurable {
    private val registry = project.service<CaptureRegistry>()
    private val tasks = project.service<GpuSettingsTasks>()
    private val preferences = service<GpuPreferences>()
    private val locations = service<CaptureLocations>()
    private val install = JBTextField().apply { emptyText.text = message("gpu.auto") }
    private val validation = JBLabel()
    private val cache = JBLabel()
    private val discover = JBCheckBox(message("gpu.discover"))
    private val automatic = JBCheckBox(message("gpu.automatic"))
    private val probable = JBCheckBox(message("gpu.showProbable"))
    private val recordedRoot = JBTextField()
    private val localRoot = JBTextField()
    private val retain = JBCheckBox(message("gpu.retain"))
    private val capacity = JSpinner(SpinnerNumberModel(128, 1, 128, 1))
    private val timeout = JSpinner(SpinnerNumberModel(120, 10, 600, 1))
    private val directories = DefaultListModel<Path>()
    private val list = JBList(directories)
    private val model = CaptureTable()
    private val table = JBTable(model).apply {
        autoResizeMode = JBTable.AUTO_RESIZE_OFF
        preferredScrollableViewportSize = JBUI.size(620, 150)
        columnModel.getColumn(0).preferredWidth = JBUI.scale(240)
        columnModel.getColumn(6).preferredWidth = JBUI.scale(160)
    }
    private var refresh: Job? = null
    private var probe: Job? = null
    private val selected get() = model.rows.getOrNull(table.selectedRow)?.first()

    override fun getDisplayName() = message("gpu.title")
    override fun getId() = "slanglsp.GpuAnalysis"

    override fun createComponent() = panel {
        group(message("gpu.machine")) {
            row(message("gpu.install")) {
                cell(install).align(Align.FILL).resizableColumn()
                button(message("gpu.validate")) { validateInstallation() }
            }
            row { cell(validation) }
            row { cell(retain) }
            row(message("gpu.limit")) {
                cell(capacity)
                label(message("gpu.timeout"))
                cell(timeout)
            }
            row {
                cell(cache)
                button(message("gpu.clear")) { tasks.configure(true) }
            }
        }
        group(message("gpu.project")) {
            row { cell(discover) }
            row { cell(automatic) }
            row { cell(probable) }
            row(message("gpu.recordedRoot")) { cell(recordedRoot).align(Align.FILL) }
            row(message("gpu.localRoot")) { cell(localRoot).align(Align.FILL) }
            row(message("gpu.directories")) {
                cell(JBScrollPane(list).apply { preferredSize = JBUI.size(420, 72) }).align(Align.FILL)
            }
            row {
                button(message("gpu.add")) {
                    FileChooser.chooseFiles(FileChooserDescriptorFactory.singleDir(), project, null) { files ->
                        for (file in files) {
                            val path = file.toNioPath()
                            if (!directories.contains(path)) directories.addElement(path)
                        }
                    }
                }
                button(message("gpu.remove")) { list.selectedValue?.let(directories::removeElement) }
            }
            row { cell(JBScrollPane(table)).align(Align.FILL).resizableColumn() }.resizableRow()
            row {
                button(message("renderdoc.import.title")) {
                    val descriptor = FileChooserDescriptorFactory.multiFiles().withExtensionFilter("rdc")
                    FileChooser.chooseFiles(descriptor, project, null) { files ->
                        project.service<CaptureImportTasks>().start(files.map { it.toNioPath() })
                    }
                }
                button(message("gpu.reanalyze")) {
                    selected?.let { project.service<CaptureImportTasks>().start(listOf(Path.of(it)), true) }
                }
                button(message("gpu.enable")) { selected?.let { registry.enable(it, true) } }
                button(message("gpu.disable")) { selected?.let { registry.enable(it, false) } }
                button(message("gpu.remove")) { selected?.let(registry::remove) }
            }
        }.enabled(ProjectTrust.isTrusted(project))
    }.also {
        reset()
        val modality = ModalityState.any().asContextElement()
        refresh = tasks.scope.launch(Dispatchers.IO + modality) {
            while (isActive) {
                val data = rows()
                val bytes = try {
                    StringUtil.formatFileSize(service<CaptureAnalysis>().diskBytes())
                } catch (_: IOException) {
                    "—"
                }
                withContext(Dispatchers.EDT) {
                    cache.text = message("gpu.cache", bytes)
                    if (model.rows != data) {
                        val path = selected
                        model.rows = data
                        model.fireTableDataChanged()
                        val index = data.indexOfFirst { row -> row.first() == path }
                        if (index >= 0) table.setRowSelectionInterval(index, index)
                    }
                }
                delay(1.seconds)
            }
        }
    }

    private fun rows(): List<List<String>> {
        val state = registry.state
        val fragments = project.service<RuntimeIndex>().snapshot.fragments
        return (state.captures.keys + registry.status.keys).sorted().map { path ->
            val fragment = fragments[path]
            val data = fragment?.versions?.capture
                ?: state.captures[path]?.let { service<CaptureAnalysis>().metadata(it) }
            val status = when {
                path in state.disabled -> message("gpu.disabled")
                registry.errors.containsKey(path) -> message("gpu.FAILED") + ": " + registry.errors[path]?.name
                else -> message("gpu.${registry.status[path]?.name ?: state.statuses[path] ?: "DISCOVERED"}")
            }
            val date = data?.captureTime?.let { DateFormat.getDateTimeInstance().format(Date(it * 1000)) }
            listOf(
                path, data?.application ?: "—", date ?: "—", data?.header?.api ?: "—",
                fragment?.matchedCount?.toString() ?: "—", fragment?.verifiedCount?.toString() ?: "—",
                status, state.launches[Path.of(path).parent?.toString()] ?: "—",
            )
        }
    }

    private fun options() = GpuPreferences.State(
        install.text.trim(), retain.isSelected, capacity.value as Int, timeout.value as Int,
    )

    private fun validateInstallation() {
        probe?.cancel()
        val settings = options().settings()
        validation.text = "…"
        probe = tasks.scope.launch(ModalityState.current().asContextElement()) {
            val (result, detail) = try {
                val found = service<RenderDocRuntime>().installation(settings, refresh = true)
                val host = if (found.host.standalone) "Python" else "qrenderdoc"
                val summary = listOf("RenderDoc ${found.version}", host, found.localApis.joinToString())
                    .filter(String::isNotEmpty).joinToString(" · ")
                summary to found.host.executable.toString()
            } catch (error: IOException) {
                val summary = when ((error as? RenderDocException)?.reason) {
                    Failure.BINDINGS -> message("renderdoc.validate.bindings")
                    Failure.ISOLATION -> message("renderdoc.isolation")
                    Failure.TIMEOUT -> message("renderdoc.import.timeout")
                    Failure.EXIT, Failure.PROTOCOL, Failure.START -> message("renderdoc.validate.worker")
                    else -> message("renderdoc.import.unavailable")
                }
                summary to error.message.orEmpty().take(2048)
            }
            withContext(Dispatchers.EDT) {
                validation.text = result
                validation.setToolTipText(HtmlChunk.text(detail))
            }
        }
    }

    override fun isModified(): Boolean {
        val state = registry.state
        return options() != preferences.state || discover.isSelected != state.discover ||
            recordedRoot.text != state.recordedRoot || localRoot.text != state.localRoot ||
            automatic.isSelected != state.automatic || probable.isSelected != state.probable ||
            directories.elements().toList().toSet() != locations.trusted(project)
    }

    override fun apply() {
        val value = options()
        val recorded = recordedRoot.text.trim().replace('\\', '/').trimEnd('/')
        val local = localRoot.text.trim().replace('\\', '/').trimEnd('/')
        if (recorded.isEmpty() != local.isEmpty() ||
            local.isNotEmpty() && ExecutableFinder.absolutePath(local) == null
        ) throw ConfigurationException(message("gpu.absolute"))
        if (value.installation.isNotBlank() && ExecutableFinder.absolutePath(value.installation) == null) {
            throw ConfigurationException(message("gpu.absolute"))
        }
        if (preferences.state != value) {
            preferences.apply(value)
            tasks.configure(false)
        }
        if (!ProjectTrust.isTrusted(project)) return
        if (recorded != registry.state.recordedRoot || local != registry.state.localRoot) {
            registry.mapSources(recorded, local)
        }
        val old = locations.trusted(project)
        val next = directories.elements().toList().toSet()
        for (path in old - next) locations.set(project, path, false)
        registry.preferences(discover.isSelected, automatic.isSelected, probable.isSelected)
        for (path in next - old) locations.set(project, path, true)
        DaemonCodeAnalyzer.getInstance(project).restart("GPU settings changed")
    }

    override fun reset() {
        val value = preferences.state
        install.text = value.installation
        retain.isSelected = value.retain
        capacity.value = value.capacity.coerceIn(1, 128)
        timeout.value = value.timeout.coerceIn(10, 600)
        discover.isSelected = registry.state.discover
        automatic.isSelected = registry.state.automatic
        probable.isSelected = registry.state.probable
        recordedRoot.text = registry.state.recordedRoot
        localRoot.text = registry.state.localRoot
        directories.clear()
        directories.addAll(locations.trusted(project))
    }

    override fun disposeUIResources() {
        refresh?.cancel()
        probe?.cancel()
    }
}
