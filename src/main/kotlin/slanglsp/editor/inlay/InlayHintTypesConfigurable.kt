package slanglsp.editor.inlay

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import slanglsp.SlangBundle.message
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings

internal class InlayHintTypesConfigurable(private val project: Project) :
    BoundSearchableConfigurable(message("settings.inlay.types"), "settings.inlays", "slanglsp.InlayHintTypes") {
    private val settings = ProjectSettings.getInstance(project)
    private var edited = settings.getState()

    override fun createPanel() = panel {
        row {
            checkBox(message("settings.show.inlay.hints.for.deduced.types"))
                .bindSelected({ edited.enableInlayHintsForDeducedTypes }, { edited.enableInlayHintsForDeducedTypes = it })
        }
        row {
            checkBox(message("settings.show.inlay.hints.for.parameter.names"))
                .bindSelected({ edited.enableInlayHintsForParameterNames }, { edited.enableInlayHintsForParameterNames = it })
        }
    }

    override fun reset() {
        edited = settings.getState()
        super.reset()
    }

    override fun apply() {
        super.apply()
        val previous = settings.getState()
        val next = previous.copy(
            enableInlayHintsForDeducedTypes = edited.enableInlayHintsForDeducedTypes,
            enableInlayHintsForParameterNames = edited.enableInlayHintsForParameterNames,
        )
        if (next != previous) {
            settings.setState(next)
            project.getServiceIfCreated(PushToHint::class.java)?.settingsChanged()
            ServerSettings.notifySettingsChanged(project)
            DaemonCodeAnalyzer.getInstance(project).settingsChanged()
        }
    }
}
