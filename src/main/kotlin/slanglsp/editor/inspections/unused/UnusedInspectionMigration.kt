package slanglsp.editor.inspections.unused

import com.intellij.codeInspection.ex.InspectionProfileImpl
import com.intellij.codeInspection.ex.InspectionToolRegistrar
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.profile.codeInspection.ProjectInspectionProfileManager
import com.intellij.util.text.UniqueNameGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.settings.project.ProjectSettings

internal class UnusedInspectionMigration : ProjectActivity, DumbAware {
    override suspend fun execute(project: Project) {
        if (ProjectSettings.getInstance(project).getState().useSlangdUnusedDiagnosticsOnly) {
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed) {
                    migrateUnusedInspection(project)
                }
            }
        }
    }
}

/** Transfers the old per-project opt-out to the native profile without changing an IDE-wide profile. */
internal fun migrateUnusedInspection(project: Project) {
    val settings = ProjectSettings.getInstance(project)
    val state = settings.getState()
    if (!state.useSlangdUnusedDiagnosticsOnly) {
        return
    }

    val manager = ProjectInspectionProfileManager.getInstance(project)
    val current = manager.currentProfile
    val id = UnusedSymbolsInspection.ID
    val inspection = current.getToolsOrNull(id, project) ?: return
    if (inspection.isEnabled) {
        if (current.isProjectLevel) {
            current.setToolEnabled(id, false, project)
        } else {
            val name = UniqueNameGenerator.generateUniqueName(
                message("settings.inspection.migrated.profile", current.name),
                manager.profiles.map { it.name },
            )
            val local = InspectionProfileImpl(name, InspectionToolRegistrar.getInstance(), manager)
            local.copyFrom(current)
            local.name = name
            local.isProjectLevel = true
            local.setToolEnabled(id, false, project, false)
            manager.addProfile(local)
            manager.setRootProfile(name)
        }
    }
    settings.setState(state.copy(useSlangdUnusedDiagnosticsOnly = false))
}
