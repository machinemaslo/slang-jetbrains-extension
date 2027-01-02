package slanglsp.build.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.impl.status.EditorBasedStatusBarPopup
import com.intellij.openapi.wm.impl.status.widget.StatusBarEditorBasedWidgetFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderVariant
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.ValidationCoverage
import slanglsp.language.SlangFileType
import slanglsp.settings.project.ProjectSettings

private const val WIDGET_ID = "Slang.ShaderConfiguration"

internal class ShaderConfigurationWidgetFactory : StatusBarEditorBasedWidgetFactory() {
    override fun getId() = WIDGET_ID
    override fun getDisplayName() = message("build.ui.widget")
    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget =
        ShaderConfigurationWidget(project, scope)
}

private class ShaderConfigurationWidget(project: Project, scope: CoroutineScope) :
    EditorBasedStatusBarPopup(project, false, scope) {
    private val validation by lazy {
        ProjectSettings.getInstance(project).onChange(this) { update() }
        val service = project.service<ShaderValidation>()
        val watcher = scope.launch { service.revision.collect { update() } }
        if (!Disposer.tryRegister(this) { watcher.cancel() }) watcher.cancel()
        service
    }

    override fun ID() = WIDGET_ID
    override fun createInstance(project: Project): StatusBarWidget = ShaderConfigurationWidget(project, scope)

    override fun getWidgetState(file: VirtualFile?): WidgetState {
        if (file?.fileType !== SlangFileType) return WidgetState.HIDDEN
        val options = project.service<ShaderBuildSettings>().options
        val coverage = validation.coverage(file)
        val label = configurationLabel(options, coverage) ?: return WidgetState.HIDDEN
        val active = options.active
        val details = active.displayName()
        if (coverage.total == 0) return WidgetState(details, label, true)
        val tooltip = message(
            "build.ui.coverage", details, coverage.verified, coverage.failed, coverage.unavailable,
            coverage.skipped, coverage.stale, coverage.cancelled, coverage.running, coverage.compiledOnly, coverage.frontendOnly,
        )
        return WidgetState(tooltip, label, true)
    }

    override fun createPopup(context: DataContext): ListPopup {
        val group = DefaultActionGroup()
        for (variant in project.service<ShaderBuildSettings>().options.variants) {
            group.add(SelectConfiguration(variant))
        }
        group.addSeparator()
        val manager = ActionManager.getInstance()
        group.add(manager.getAction("Slang.CompileCurrentShader"))
        group.add(manager.getAction("Slang.ValidateAllShaderVariants"))
        group.add(manager.getAction("Slang.ShaderBuildSettings"))
        return JBPopupFactory.getInstance().createActionGroupPopup(
            message("build.ui.choose"), group, context, JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true,
        )
    }
}

internal fun configurationLabel(options: BuildOptions, coverage: ValidationCoverage): String? {
    val active = options.active
    val label = message("build.ui.title", StringUtil.shortenTextWithEllipsis(active.name, 24, 6))
    return when {
        coverage.failed > 0 -> message("build.ui.widget.failed", label, coverage.failed)
        coverage.unavailable > 0 -> message("build.ui.widget.unavailable", label)
        coverage.skipped + coverage.stale + coverage.cancelled > 0 -> message("build.ui.widget.incomplete", label)
        coverage.running > 0 -> message("build.ui.widget.running", label)
        coverage.frontendOnly + coverage.compiledOnly > 0 -> message("build.ui.widget.incomplete", label)
        options.variants.size == 1 && active == ShaderVariant() -> null
        else -> label
    }
}

internal fun ShaderVariant.displayName() = if (profile.isEmpty()) {
    message("build.ui.variant.source", name, target)
} else message("build.ui.variant", name, target, profile)

internal class SelectConfiguration(private val variant: ShaderVariant) : ToggleAction(variant.displayName()) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun isSelected(event: AnActionEvent) =
        event.project?.service<ShaderBuildSettings>()?.options?.active == variant

    override fun setSelected(event: AnActionEvent, state: Boolean) {
        if (!state) return
        val settings = event.project?.service<ShaderBuildSettings>() ?: return
        val options = settings.options
        if (variant in options.variants) settings.options = options.copy(selected = variant.name)
    }
}
