package slanglsp.editor.actions.renderdoc

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust

internal class CaptureConfigurationType : ConfigurationTypeBase(
    "SlangRenderDoc", message("gpu.run.name"), message("gpu.run.description"), AllIcons.Actions.Execute,
) {
    init {
        addFactory(object : ConfigurationFactory(this) {
            override fun getId() = "SlangRenderDoc"
            override fun getOptionsClass() = CaptureOptions::class.java
            override fun createTemplateConfiguration(project: Project) = CaptureConfiguration(project, this).apply {
                settings.frame = -1
                settings.onReload = true
            }
        })
    }
}

internal class CaptureOptions : RunConfigurationOptions() {
    var executable by string()
    var directory by string()
    var arguments by string()
    var frame by property(0)
    var analyze by property(true)
    var onReload by property(false)
    var history by property(5)
}

internal class CaptureConfiguration(project: Project, factory: ConfigurationFactory) :
    RunConfigurationBase<CaptureOptions>(project, factory, message("gpu.run.name")) {
    val settings get() = options as CaptureOptions

    override fun getConfigurationEditor() = CaptureSettings()

    override fun checkConfiguration() {
        val data = settings
        try {
            if (!Path.of(data.executable.orEmpty()).isAbsolute ||
                !data.directory.isNullOrBlank() && !Path.of(data.directory.orEmpty()).isAbsolute ||
                data.frame !in -1..1_000_000 || data.history !in 1..100
            ) throw RuntimeConfigurationError(message("gpu.run.invalid"))
        } catch (_: InvalidPathException) {
            throw RuntimeConfigurationError(message("gpu.run.invalid"))
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment) = RunProfileState { _, _ ->
        if (!ProjectTrust.isTrusted(project)) throw ExecutionException(message("gpu.launchFailed"))
        DefaultExecutionResult(start())
    }

    fun start(): CaptureProcess {
        val data = settings
        val file = Path.of(data.executable.orEmpty())
        val directory = data.directory?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: file.parent
        val handler = CaptureProcess()
        project.service<CaptureLaunch>().start(
            file, ParametersListUtil.parse(data.arguments.orEmpty()), name, directory, data.frame, data.analyze,
            handler, data.onReload, data.history,
        )
        return handler
    }
}

internal class CaptureSettings : SettingsEditor<CaptureConfiguration>() {
    private val executable = JBTextField()
    private val directory = JBTextField()
    private val arguments = JBTextField()
    private val frame = JSpinner(SpinnerNumberModel(-1, -1, 1_000_000, 1))
    private val analyze = JBCheckBox(message("gpu.run.analyze"))
    private val reload = JBCheckBox(message("gpu.run.reload"))
    private val history = JSpinner(SpinnerNumberModel(5, 1, 100, 1))

    override fun createEditor() = panel {
        row(message("gpu.run.executable")) { cell(executable).align(AlignX.FILL) }
        row(message("gpu.run.directory")) { cell(directory).align(AlignX.FILL) }
        row(message("gpu.run.arguments")) { cell(arguments).align(AlignX.FILL) }
        row(message("gpu.run.frame")) { cell(frame).comment(message("gpu.run.frame.help")) }
        row { cell(analyze) }
        row { cell(reload).comment(message("gpu.run.reload.help")) }
        row(message("gpu.run.history")) { cell(history) }
    }

    override fun resetEditorFrom(configuration: CaptureConfiguration) {
        val data = configuration.settings
        executable.text = data.executable.orEmpty()
        directory.text = data.directory.orEmpty()
        arguments.text = data.arguments.orEmpty()
        frame.value = data.frame
        analyze.isSelected = data.analyze
        reload.isSelected = data.onReload
        history.value = data.history
    }

    override fun applyEditorTo(configuration: CaptureConfiguration) {
        val data = configuration.settings
        data.executable = executable.text.trim()
        data.directory = directory.text.trim()
        data.arguments = arguments.text
        data.frame = frame.value as Int
        data.analyze = analyze.isSelected
        data.onReload = reload.isSelected
        data.history = history.value as Int
    }
}
