package slanglsp.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFrame
import com.intellij.util.Alarm
import javax.swing.SwingUtilities
import slanglsp.discovery.ExecutableLocator
import slanglsp.discovery.VcpkgDiscoveryService
import slanglsp.language.SlangFileType
import slanglsp.server.nativeclient.restartSlangClient
import slanglsp.settings.project.ProjectSettings

/** Retries only after startup failed to locate slangd, without polling. */
@Service(Service.Level.PROJECT)
class ServerRecovery(private val project: Project) : Disposable, ApplicationActivationListener, FileEditorManagerListener {
    private val checks = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val vcpkg = project.getService(VcpkgDiscoveryService::class.java)

    private class MissingAttempt {
        var latestCheck: Any? = null
        var popupShown = false
    }

    private var missingAttempt: MissingAttempt? = null

    init {
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(ApplicationActivationListener.TOPIC, this)
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, this)
    }

    override fun applicationActivated(frame: IdeFrame) {
        retry()
    }

    override fun selectionChanged(event: FileEditorManagerEvent) {
        val editor = event.newEditor as? TextEditor ?: return
        if (isSlangEditor(editor)) {
            retry()
        }
    }

    @Synchronized
    fun missingExecutable() {
        if (missingAttempt == null && !project.isDisposed) {
            missingAttempt = MissingAttempt()
            // Startup can have seen a cached miss. Try discovery again before showing recovery options.
            retry()
        }
    }

    @Synchronized
    fun executableFound() {
        missingAttempt = null
    }

    @Synchronized
    fun retry() {
        val attempt = missingAttempt ?: return
        if (!project.isDisposed && !checks.isDisposed) {
            val request = Any()
            attempt.latestCheck = request
            checks.cancelAllRequests()
            checks.addRequest({ check(attempt, request) }, 200)
        }
    }

    private fun check(attempt: MissingAttempt, request: Any) {
        if (project.isDisposed || !isCurrentCheck(attempt, request)) {
            return
        }
        vcpkg.invalidate()
        val discovery by lazy(LazyThreadSafetyMode.NONE, vcpkg::discoveryAttempt)
        val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
        val found = ExecutableLocator.locateSlangd(project, settings) {
            vcpkg.refreshExecutable(discovery)
        } != null
        val manifest = if (found) {
            null
        } else {
            val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
            discovery?.importManifest(file?.takeIf { it.isInLocalFileSystem }?.toNioPath())
        }
        ApplicationManager.getApplication()
            .invokeLater(
                Runnable {
                    if (project.isDisposed || (!found && !isEditingSlang()) || !acceptResult(attempt, request, found)) {
                        return@Runnable
                    }
                    if (found) {
                        restartSlangClient(project)
                    } else {
                        showMissingDaemonPopup(project, manifest)
                    }
                },
                ModalityState.nonModal(),
                project.disposed,
            )
    }

    @Synchronized
    private fun isCurrentCheck(attempt: MissingAttempt, request: Any): Boolean =
        missingAttempt === attempt && attempt.latestCheck === request

    @Synchronized
    private fun acceptResult(attempt: MissingAttempt, request: Any, found: Boolean): Boolean {
        if (!isCurrentCheck(attempt, request)) {
            return false
        }
        if (found) {
            missingAttempt = null
        } else if (attempt.popupShown) {
            return false
        } else {
            attempt.popupShown = true
        }
        return true
    }

    private fun isEditingSlang(): Boolean {
        val editor = FileEditorManager.getInstance(project).selectedEditor as? TextEditor ?: return false
        return isSlangEditor(editor) &&
            SwingUtilities.getWindowAncestor(editor.editor.contentComponent)?.isActive != false
    }

    private fun isSlangEditor(editor: TextEditor): Boolean =
        editor.isValid && !editor.editor.isViewer &&
            editor.file?.let { it.isValid && it.isInLocalFileSystem && it.fileType === SlangFileType } == true

    override fun dispose() {
        executableFound()
    }

    companion object {
        fun retryIfMissing(project: Project) {
            project.getServiceIfCreated(ServerRecovery::class.java)?.retry()
        }
    }
}
