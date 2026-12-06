package slanglsp.discovery.managed

import com.intellij.ide.BrowserUtil
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import slanglsp.SlangBundle.message

internal fun createUpdateNotification(
    installed: SlangVersion,
    available: SlangVersion,
    install: (Project?) -> Unit,
): Notification {
    val releaseNotes = NotificationAction.createSimple(message("server.managed.update.release.notes")) {
        BrowserUtil.browse(available.releaseNotesUrl)
    }

    return Notification(
        "Slang Updates",
        message("server.managed.update.title"),
        message("server.managed.update.message", available.text, installed.text),
        NotificationType.INFORMATION,
    ).setSuggestionType(true)
        .addAction(NotificationAction.create(message("server.managed.update.action")) { event, _ ->
            install(event.project)
        })
        .addAction(releaseNotes)
}
