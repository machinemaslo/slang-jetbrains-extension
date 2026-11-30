package slanglsp.server

import com.intellij.openapi.project.Project
import slanglsp.discovery.ExecutableLocator
import slanglsp.settings.project.ProjectSettings

internal object ServerConnection {
    fun findEditorExecutable(project: Project): String? {
        val exePath = findExecutable(project)
        if (exePath != null) {
            project.getServiceIfCreated(ServerRecovery::class.java)?.executableFound()
        } else {
            project.getService(ServerRecovery::class.java).missingExecutable()
        }
        return exePath
    }

    fun findExecutable(project: Project): String? {
        return ExecutableLocator.findSlangd(project, ProjectSettings.getInstance(project).getState())
    }
}
