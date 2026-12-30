package slanglsp.build

import com.intellij.build.BuildViewManager
import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.process.NopProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.textFieldWithBrowseButton
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ui.SelectedEntry
import slanglsp.build.ui.ShaderBuild
import slanglsp.language.SlangFileType
import slanglsp.language.isAsciiIdentifier

internal class ShaderRunType : ConfigurationTypeBase(
    "SlangShader", message("build.run.name"), message("build.run.description"), AllIcons.Actions.Compile,
) {
    init {
        addFactory(object : ConfigurationFactory(this) {
            override fun getId() = "SlangShader"
            override fun getOptionsClass() = ShaderRunOptions::class.java
            override fun createTemplateConfiguration(project: Project) = ShaderRunConfiguration(project, this)
        })
    }
}

internal class ShaderRunOptions : RunConfigurationOptions() {
    var source by string()
    var entry by string()
    var variant by string()
}

internal class ShaderRunConfiguration(project: Project, factory: ConfigurationFactory) :
    RunConfigurationBase<ShaderRunOptions>(project, factory, message("build.run.name")) {
    val settings get() = options as ShaderRunOptions

    override fun getConfigurationEditor() = ShaderRunEditor(project)

    private fun variant(): ShaderVariant? {
        val builds = project.service<ShaderBuildSettings>().options
        return if (settings.variant.isNullOrEmpty()) builds.active else builds.variants.find { it.name == settings.variant }
    }

    private fun path(): Path? = try {
        val path = Path.of(settings.source.orEmpty())
        if (path.isAbsolute) path else project.basePath?.let { Path.of(it).resolve(path) }
    } catch (_: InvalidPathException) {
        null
    }

    override fun checkConfiguration() {
        if (settings.source.isNullOrBlank() || path() == null || !settings.entry.orEmpty().isAsciiIdentifier() || variant() == null) {
            throw RuntimeConfigurationError(message("build.run.invalid"))
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment) = RunProfileState { _, _ ->
        if (!ProjectTrust.isTrusted(project)) throw ExecutionException(message("build.trust.required"))
        val source = path() ?: throw ExecutionException(message("build.run.invalid"))
        val selected = variant() ?: throw ExecutionException(message("build.run.invalid"))
        DefaultExecutionResult(project.service<RunShaders>().start(source, settings.entry.orEmpty(), selected))
    }
}

internal class ShaderRunEditor(private val project: Project) : SettingsEditor<ShaderRunConfiguration>() {
    private val source = textFieldWithBrowseButton(
        project, FileChooserDescriptorFactory.singleFile().withExtensionFilter(SlangFileType),
    )
    private val entry = JBTextField()
    private class Choice(val name: String?) {
        override fun toString(): String = name ?: message("build.run.active")
    }

    private val selection = ComboBox<Choice>()

    override fun createEditor() = panel {
        row(message("build.run.source")) { cell(source).align(AlignX.FILL) }
        row(message("build.run.entry")) { cell(entry).align(AlignX.FILL) }
        row(message("build.run.variant")) { cell(selection).align(AlignX.FILL) }
    }

    override fun resetEditorFrom(configuration: ShaderRunConfiguration) {
        source.text = configuration.settings.source.orEmpty()
        entry.text = configuration.settings.entry.orEmpty()
        val saved = configuration.settings.variant?.takeIf(String::isNotEmpty)
        val variants = project.service<ShaderBuildSettings>().options.variants.map { it.name }
        val choices = buildList {
            add(Choice(null))
            variants.mapTo(this, ::Choice)
            if (saved != null && saved !in variants) add(Choice(saved))
        }
        selection.model = DefaultComboBoxModel(choices.toTypedArray())
        selection.selectedItem = choices.first { it.name == saved }
    }

    override fun applyEditorTo(configuration: ShaderRunConfiguration) {
        configuration.settings.source = source.text.trim()
        configuration.settings.entry = entry.text.trim()
        configuration.settings.variant = (selection.selectedItem as? Choice)?.name
    }
}

@Service(Service.Level.PROJECT)
internal class RunShaders(private val project: Project, private val scope: CoroutineScope) {
    fun start(source: Path, entry: String, variant: ShaderVariant): ShaderProcess {
        val handler = ShaderProcess()
        handler.track(scope.launch {
            val selection = constrainedReadAction(
                ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project),
            ) {
                val file = LocalFileSystem.getInstance().findFileByNioFile(source.normalize()) ?: return@constrainedReadAction null
                val psi = PsiManager.getInstance(project).findFile(file) ?: return@constrainedReadAction null
                val named = ShaderTargets.declared(psi).filter { it.entry == entry }
                val matches = ShaderTargets.active(project, named, variant)
                val offset = matches.map { it.offset }.distinct().singleOrNull() ?: return@constrainedReadAction null
                val name = psi.findElementAt(offset) ?: return@constrainedReadAction null
                SelectedEntry(SmartPointerManager.createPointer(name), matches)
            }
            if (selection == null) {
                NotificationGroupManager.getInstance().getNotificationGroup("Slang LSP")
                    .createNotification(message("build.run.missing", entry, source), NotificationType.ERROR).notify(project)
                return@launch
            }
            val success = ShaderBuild(project, project.service<BuildViewManager>()).run(selection.file, selection, variant) {
                target, selected -> project.service<ShaderCompiler>().compile(target, selected)
            }
            handler.finish(if (success) 0 else 1)
        })
        return handler
    }
}

internal class ShaderProcess : NopProcessHandler() {
    private lateinit var job: Job

    fun track(task: Job) {
        job = task
        task.invokeOnCompletion { finish(1) }
    }

    fun finish(code: Int) {
        if (!isProcessTerminated) notifyProcessTerminated(code)
    }

    override fun destroyProcessImpl() {
        job.cancel()
    }
}
