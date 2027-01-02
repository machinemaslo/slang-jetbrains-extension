package slanglsp.build.ui

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.MarkupEditorFilterFactory
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderTargets
import slanglsp.build.ShaderVariant
import slanglsp.build.settings.ShaderBuildConfigurable
import slanglsp.build.validation.ShaderValidation
import slanglsp.language.SlangFileType

internal class CompileMarkers : LineMarkerProviderDescriptor() {
    override fun getName() = message("build.ui.marker")
    override fun getIcon() = AllIcons.Actions.Compile
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

    override fun collectSlowLineMarkers(
        elements: List<PsiElement>,
        result: MutableCollection<in LineMarkerInfo<*>>,
    ) {
        val file = elements.firstOrNull()?.containingFile ?: return
        if (file.virtualFile?.isInLocalFileSystem != true) return
        val entries = ShaderTargets.declared(file).groupBy { it.offset }
        if (entries.isEmpty()) return
        for (element in elements) {
            val targets = entries[element.textOffset] ?: continue
            if (element.firstChild != null || !element.textMatches(targets.first().entry)) continue
            val entry = SelectedEntry(SmartPointerManager.createPointer(element), targets)
            result.add(CompileMarker(element, entry))
        }
    }
}

/** Keep a single gutter icon for an entry annotated with several stages. */
internal class SelectedEntry(
    private val pointer: SmartPsiElementPointer<PsiElement>,
    private val targets: List<ShaderTarget>,
) {
    val file = targets.first().file
    val comparisonStages = targets.filter { it.stage == "vertex" || it.stage == "fragment" }
    val label = message("build.ui.entry", targets.first().entry, targets.joinToString { it.stage })

    /** The chooser can outlive an edit. Allow the identifier to move, but never switch entries or stages. */
    fun resolve(): List<ShaderTarget>? {
        val element = pointer.element ?: return null
        if (!element.textMatches(targets.first().entry)) return null
        val current = ShaderTargets.declared(element.containingFile).filter { it.offset == element.textOffset }
        return current.takeIf { it == targets.map { target -> target.copy(offset = element.textOffset) } }
    }
}

private class CompileMarker(element: PsiElement, entry: SelectedEntry) : LineMarkerInfo<PsiElement>(
    element, element.textRange, AllIcons.Actions.Compile, { entry.label }, null,
    GutterIconRenderer.Alignment.CENTER, { entry.label },
) {
    private val actions = DefaultActionGroup(
        compileAction(message("build.ui.compile")) { project ->
            project.service<ShaderBuilds>().start(entry.file, entry)
        },
        compileAction(message("build.ui.configure")) { project -> chooseVariant(project, entry) },
        compileAction(message("action.Slang.ValidateAllShaderVariants.text")) { project ->
            project.service<ShaderBuilds>().validateAll(entry.file, entry)
        },
        compileAction(
            message("action.Slang.CompileAffectedShaders.text"), message("action.Slang.CompileAffectedShaders.description"),
        ) { project ->
            project.service<ShaderBuilds>().start(entry.file)
        },
    ).apply {
        for (target in entry.comparisonStages) add(CompareStage(entry, target))
        add(ActionManager.getInstance().getAction("Slang.ShaderBuildSettings"))
    }

    override fun getEditorFilter() = MarkupEditorFilterFactory.createIsNotDiffFilter()

    override fun createGutterRenderer() = object : LineMarkerGutterIconRenderer<PsiElement>(this) {
        // The editor opens the popup on left press when there is no separate click action.
        override fun isNavigateAction() = true
        override fun getPopupMenuActions() = actions
    }
}

private class CompareStage(private val entry: SelectedEntry, private val target: ShaderTarget) : ToggleAction(
    if (target.stage == "vertex") message("build.ui.compare.vertex") else message("build.ui.compare.fragment"),
) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        super.update(event)
        event.presentation.isEnabled = event.project?.let(ProjectTrust::isTrusted) == true
    }

    override fun isSelected(event: AnActionEvent) =
        event.project?.getServiceIfCreated(ShaderValidation::class.java)?.stages?.contains(target) == true

    override fun setSelected(event: AnActionEvent, state: Boolean) {
        val project = event.project ?: return
        if (!ProjectTrust.isTrusted(project)) return
        val validation = project.service<ShaderValidation>()
        if (validation.stages.contains(target) == state) return
        validation.toggleStage(target)
        if (state) project.service<ShaderBuilds>().start(entry.file, entry)
    }
}

internal class ShaderBuildSettingsAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        ShowSettingsUtil.getInstance().showSettingsDialog(project, ShaderBuildConfigurable::class.java)
    }
}

private fun compileAction(@Nls text: String, @Nls description: String? = null, run: (Project) -> Unit) =
    object : AnAction(text, description, null) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = event.project?.let(ProjectTrust::isTrusted) == true
        }

        override fun actionPerformed(event: AnActionEvent) {
            event.project?.takeIf(ProjectTrust::isTrusted)?.let(run)
        }
    }

private class VariantChoice(val variant: ShaderVariant) {
    override fun toString() = variant.displayName()
}

private fun chooseVariant(project: Project, entry: SelectedEntry) {
    val options = project.service<ShaderBuildSettings>().options
    val choices = options.variants.map(::VariantChoice)
    JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
        .setTitle(message("build.ui.choose"))
        .setSelectedValue(choices.first { it.variant == options.active }, true)
        .setItemChosenCallback { choice ->
            if (!project.isDisposed && ProjectTrust.isTrusted(project)) {
                project.service<ShaderBuilds>().start(entry.file, entry, choice.variant)
            }
        }
        .createPopup()
        .showCenteredInCurrentWindow(project)
}

internal class CompileAffectedShadersAction : ShaderFileAction() {
    override fun execute(builds: ShaderBuilds, file: VirtualFile) = builds.start(file)
}

internal class CompileCurrentShaderAction : ShaderFileAction() {
    override fun execute(builds: ShaderBuilds, file: VirtualFile) = builds.start(file, currentOnly = true)
}

internal class ValidateAllShaderVariantsAction : ShaderFileAction() {
    override fun execute(builds: ShaderBuilds, file: VirtualFile) = builds.validateAll(file)
}

internal abstract class ShaderFileAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        event.presentation.isVisible = project != null && selectedFile(event) != null
        event.presentation.isEnabled = event.presentation.isVisible && project != null && ProjectTrust.isTrusted(project)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        if (!ProjectTrust.isTrusted(project)) return
        val file = selectedFile(event) ?: return
        execute(project.service(), file)
    }

    protected abstract fun execute(builds: ShaderBuilds, file: VirtualFile)

    private fun selectedFile(event: AnActionEvent): VirtualFile? {
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE) ?: event.getData(CommonDataKeys.PSI_FILE)?.virtualFile
        return file?.takeIf { it.isValid && it.isInLocalFileSystem && it.fileType === SlangFileType }
    }
}
