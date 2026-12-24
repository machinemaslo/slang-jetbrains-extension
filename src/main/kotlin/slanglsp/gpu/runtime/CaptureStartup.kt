package slanglsp.gpu.runtime

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import slanglsp.analysis.ProjectTrust
import slanglsp.renderdoc.CaptureWatcher

internal class CaptureStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (ProjectTrust.isTrusted(project)) {
            project.service<RuntimeIndex>()
            project.service<CaptureWatcher>().start()
        }
    }
}
