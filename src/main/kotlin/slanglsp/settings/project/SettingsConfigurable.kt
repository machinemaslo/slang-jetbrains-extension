package slanglsp.settings.project

import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import javax.swing.JComponent
import slanglsp.SlangBundle.message

class SettingsConfigurable(private val project: Project) : SearchableConfigurable {
    private var gui: SettingsPanel? = null

    override fun getDisplayName() = message("settings.slang.display.name")

    override fun getId() = "slanglsp.SlangConfigurable"

    override fun createComponent(): JComponent {
        val panel = gui ?: SettingsPanel(project).also { gui = it }
        return panel.rootPanel
    }

    override fun isModified() = gui?.isModified == true

    @Throws(ConfigurationException::class)
    override fun apply() {
        gui?.apply()
    }

    override fun reset() {
        gui?.reset()
    }

    override fun disposeUIResources() {
        gui?.dispose()
        gui = null
    }
}
