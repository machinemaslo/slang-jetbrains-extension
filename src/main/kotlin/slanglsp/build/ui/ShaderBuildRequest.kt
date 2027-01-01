package slanglsp.build.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import java.util.IdentityHashMap
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderTargets
import slanglsp.build.ShaderVariant
import slanglsp.build.TargetSelection
import slanglsp.build.discoveryTracker
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.ValidationRequest
import slanglsp.build.validation.ValidationState
import slanglsp.settings.project.ProjectSettings

/** Validation produces no project artifacts. Keep one source and recipe revision for the whole batch. */
internal class ValidationSnapshot(private val project: Project) {
    private val changes = project.service<ProjectSlangChanges>()
    private val discovery = discoveryTracker(project)
    private val settings = ProjectSettings.getInstance(project)
    private val validation = project.service<ShaderValidation>()
    private val resetRevision = validation.resetRevision
    private val revision = changes.projectRevision()
    private val recipes = discovery.modificationCount
    private val state = settings.state
    private val inputs = state.sourceAnalysisSettings(ShaderVariant())
    private val requests = IdentityHashMap<ShaderVariant, ValidationRequest>()

    fun track(request: ValidationRequest) {
        // Each request owns a detached variant snapshot, retained by its report.
        requests[request.variant] = request
    }

    fun current(): Boolean {
        if (project.isDisposed || !ProjectTrust.isTrusted(project)) return false
        if (validation.resetRevision != resetRevision) return false
        if (revision != changes.projectRevision() || recipes != discovery.modificationCount) return false
        val next = settings.state
        return next.shaderBuilds.variants == state.shaderBuilds.variants && next.sourceAnalysisSettings(ShaderVariant()) == inputs
    }

    fun complete(): Boolean {
        if (requests.isEmpty() || !current()) return false
        val reports = validation.results()
        val finished = reports.count { report ->
            val request = requests[report.variant]
            request?.target == report.target && (report.state == ValidationState.PASSED || report.state == ValidationState.FAILED)
        }
        return finished == requests.size && current()
    }
}

/** Reruns keep the original source and scope even if the user has moved to another editor. */
internal data class ShaderBuildRequest(
    val file: VirtualFile,
    val entry: SelectedEntry?,
    val variants: List<ShaderVariant>,
    val currentOnly: Boolean = false,
    val validation: Boolean = false,
) {
    val progress get() = if (validation) message("build.ui.validate.progress") else message("build.ui.progress")

    fun available(project: Project, variant: ShaderVariant): Boolean {
        if (!file.isValid) return false
        val options = project.service<ShaderBuildSettings>().options
        return if (validation || entry != null) variant in options.variants else variant == options.active
    }

    suspend fun resolve(project: Project, variant: ShaderVariant): TargetSelection? = constrainedReadAction(
        ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project),
    ) {
        if (!available(project, variant)) return@constrainedReadAction null
        val candidates = if (entry != null) {
            if (entry.file != file) return@constrainedReadAction null
            entry.resolve() ?: return@constrainedReadAction null
        } else {
            val source = PsiManager.getInstance(project).findFile(file) ?: return@constrainedReadAction null
            if (currentOnly) ShaderTargets.declared(source) else ShaderTargets.affected(source, variant)
        }
        ShaderTargets.selection(project, candidates, variant)
    }
}

internal class RerunShaders(
    private val request: ShaderBuildRequest,
    failedOnly: Boolean = false,
) : AnAction(
    when {
        failedOnly -> message("build.ui.rerun.failed")
        request.validation -> message("build.ui.rerun.validation")
        else -> message("build.ui.rerun")
    },
    null,
    if (failedOnly) AllIcons.RunConfigurations.RerunFailedTests else AllIcons.Actions.Rerun,
) {
    @Volatile
    var variants: List<ShaderVariant> = emptyList()

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = variants.isNotEmpty() && request.file.isValid &&
            event.project?.let(ProjectTrust::isTrusted) == true
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val previous = variants
        if (previous.isEmpty() || !request.file.isValid) return
        val options = project.service<ShaderBuildSettings>().options
        val selected = if (request.entry == null && !request.validation) {
            listOf(options.active)
        } else {
            previous.map { original -> options.variants.find { it.name == original.name } ?: original }
        }
        project.service<ShaderBuilds>().start(request.copy(variants = selected))
    }
}
