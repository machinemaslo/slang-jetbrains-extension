package slanglsp.settings.project

import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import javax.swing.JComponent
import slanglsp.SlangBundle.message

class SettingsConfigurable(private val project: Project) : SearchableConfigurable {
    private var gui: SettingsPanel? = null
    private var revealSlangdDirectoryOnCreate = false

    override fun getDisplayName() = message("settings.slang.display.name")

    override fun getId() = "slanglsp.SlangConfigurable"

    override fun createComponent(): JComponent {
        val panel = gui ?: SettingsPanel().also {
            it.createUI(project)
            gui = it
            project.putUserData(openPanel, it)
            if (revealSlangdDirectoryOnCreate) {
                revealSlangdDirectoryOnCreate = false
                it.revealSlangdDirectory()
            }
        }

        return panel.rootPanel
    }

    internal fun revealSlangdDirectory() {
        // Non-modal Settings may reuse the existing configurable rather than the newly selected instance.
        val panel = project.getUserData(openPanel)
        if (panel == null) {
            revealSlangdDirectoryOnCreate = true
        } else {
            panel.revealSlangdDirectory()
        }
    }

    override fun isModified() = gui?.isModified == true

    override fun apply() {
        gui?.apply()
    }

    override fun reset() {
        gui?.reset()
    }

    override fun disposeUIResources() {
        if (project.getUserData(openPanel) === gui) {
            project.putUserData(openPanel, null)
        }
        gui = null
    }
}

private val openPanel = Key.create<SettingsPanel>("slanglsp.openSettingsPanel")
