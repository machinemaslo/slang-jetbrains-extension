package slanglsp.server

import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import slanglsp.SlangBundle.message
import slanglsp.settings.project.SettingsConfigurable

internal fun showMissingDaemonDialog(project: Project) {
    val confirmed = MessageDialogBuilder.okCancel(message("server.missing.title"), message("server.missing.message"))
        .yesText(message("server.missing.open.settings"))
        .icon(Messages.getInformationIcon())
        .ask(project)
    if (!confirmed || project.isDisposed) {
        return
    }

    ShowSettingsUtil.getInstance().showSettingsDialog(project, SettingsConfigurable::class.java) {
        it.revealSlangdDirectory()
    }
}
