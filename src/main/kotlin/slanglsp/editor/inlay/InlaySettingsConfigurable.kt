package slanglsp.editor.inlay

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import javax.swing.JCheckBox
import slanglsp.SlangBundle.message
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.ProjectSettings.InlayVisibility

internal class InlaySettingsConfigurable(private val project: Project) :
    BoundSearchableConfigurable(message("settings.slang.display.name"), "settings.inlays", "slanglsp.InlayHints") {
    private val settings = ProjectSettings.getInstance(project)
    private var edited = settings.getState()

    override fun createPanel() = panel {
        lateinit var enabled: Cell<JCheckBox>
        row {
            enabled = checkBox(message("settings.inlay.enable"))
                .bindSelected({ edited.enableInlayHints }, { edited.enableInlayHints = it })
        }
        row {
            checkBox(message("settings.inlay.reserve.gesture"))
                .bindSelected({ edited.reservePushToHint }, { edited.reservePushToHint = it })
                .comment(message("settings.inlay.gesture.help"))
        }.enabledIf(enabled.selected)
        row(message("settings.inlay.visibility")) {
            comboBox(InlayVisibility.entries, textListCellRenderer("") { visibility ->
                when (visibility) {
                    InlayVisibility.ALWAYS -> message("settings.inlay.visibility.always")
                    InlayVisibility.PUSH_TO_HINT -> message("settings.inlay.visibility.push")
                    InlayVisibility.NEVER -> message("settings.inlay.visibility.never")
                }
            }).bindItem({ edited.defaultInlayVisibility() }, { value ->
                if (value != null && value != edited.defaultInlayVisibility()) {
                    edited.inlayVisibility = value
                }
            })
        }.enabledIf(enabled.selected)
    }

    override fun reset() {
        edited = settings.getState()
        super.reset()
    }

    override fun apply() {
        super.apply()
        val previous = settings.getState()
        val next = previous.copy(
            enableInlayHints = edited.enableInlayHints,
            reservePushToHint = edited.reservePushToHint,
            inlayVisibility = edited.inlayVisibility,
        )
        if (next == previous) {
            return
        }
        settings.setState(next)
        if (settings.pushToHintEnabled()) {
            project.service<PushToHint>().settingsChanged()
        } else {
            project.getServiceIfCreated(PushToHint::class.java)?.settingsChanged()
        }
        ServerSettings.notifySettingsChanged(project)
        DaemonCodeAnalyzer.getInstance(project).settingsChanged()
    }
}
