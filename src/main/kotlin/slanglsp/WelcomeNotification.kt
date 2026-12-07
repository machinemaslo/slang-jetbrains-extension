package slanglsp

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.InstalledPluginsState
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.BrowseNotificationAction
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import slanglsp.SlangBundle.message

private const val PLUGIN_ID = "slanglsp_r"
private const val WELCOME_SHOWN = "slanglsp.welcome.shown"

// Inherit the JVM defaults directly so Kotlin does not generate a bridge to checkUnloadPlugin.
@JvmDefaultWithoutCompatibility
internal class WelcomeNotificationListener : DynamicPluginListener {
    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        val id = pluginDescriptor.pluginId
        if (id.idString != PLUGIN_ID) {
            return
        }

        val installs = InstalledPluginsState.getInstance()
        val freshInstall = installs.wasInstalledWithoutRestart(id)
        // The installer can record the change after loading the plugin.
        ApplicationManager.getApplication().invokeLater {
            if (installs.wasUpdated(id) || !(freshInstall || installs.wasInstalledWithoutRestart(id))) {
                return@invokeLater
            }

            val properties = PropertiesComponent.getInstance()
            if (!properties.getBoolean(WELCOME_SHOWN)) {
                showWelcomeNotification()
                properties.setValue(WELCOME_SHOWN, true)
            }
        }
    }
}

internal fun showWelcomeNotification(project: Project? = null) {
    Notification("Slang LSP", message("welcome.title"), "", NotificationType.INFORMATION)
        .addAction(BrowseNotificationAction(message("welcome.documentation"), INTRODUCTION_GUIDE))
        .notify(project)
}
