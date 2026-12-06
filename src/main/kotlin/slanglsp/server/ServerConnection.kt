package slanglsp.server

import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.getClients
import slanglsp.discovery.ExecutableLocator
import slanglsp.server.nativeclient.SlangLspProvider
import slanglsp.server.nativeclient.restartSlangClient
import slanglsp.settings.ExternalSlangSettings
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

internal object ServerConnection {
    fun findEditorExecutable(project: Project): ExecutableLocator.Executable? {
        val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
        val executable = ExecutableLocator.locateSlangd(project, settings)
        if (executable != null) {
            project.getServiceIfCreated(ServerRecovery::class.java)?.executableFound()
        } else {
            project.getService(ServerRecovery::class.java).missingExecutable()
        }
        return executable
    }

    fun findExecutable(
        project: Project,
        settings: SourceAnalysisSettings = ProjectSettings.getInstance(project).sourceAnalysisSettings(),
    ): String? = ExecutableLocator.findSlangd(project, settings)

    fun setDefaultExternalDirectory(project: Project, directory: String) {
        val settings = ExternalSlangSettings.getInstance()
        if (settings.directory != directory) {
            settings.directory = directory
            for (other in ProjectManager.getInstance().openProjects) {
                if (other === project || other.isDisposed) {
                    continue
                }
                val clients = other.getServiceIfCreated(LspClientManager::class.java)?.getClients<SlangLspProvider>()
                if (!clients.isNullOrEmpty()) {
                    restartSlangClient(other)
                } else {
                    ServerRecovery.retryIfMissing(other)
                }
            }
        }
        restartSlangClient(project)
    }
}
