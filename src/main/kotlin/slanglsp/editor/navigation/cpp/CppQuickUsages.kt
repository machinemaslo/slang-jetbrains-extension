package slanglsp.editor.navigation.cpp

import com.intellij.find.actions.ShowUsagesAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import java.awt.Point
import javax.swing.SwingUtilities
import javax.swing.Timer
import slanglsp.SlangBundle
import slanglsp.editor.navigation.cpp.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.editor.navigation.isVisibleUsagePopup

internal object CppQuickUsages {
    private val log = Logger.getInstance(CppQuickUsages::class.java)
    private val popupHost = Key.create<Boolean>("slang.cpp.usages.popupHost")

    fun isPopupHost(editor: Editor): Boolean = editor.getUserData(popupHost) == true

    fun show(
        source: Editor,
        slangPopup: JBPopup,
        fallbackPosition: Point,
        location: CppLocation,
        current: () -> Boolean,
        configuration: ActiveCppConfiguration?,
        finished: () -> Unit,
    ) {
        val project = source.project
        val root = SwingUtilities.getRootPane(source.contentComponent)
        if (project == null || root == null || project.isDisposed || source.isDisposed ||
            !source.contentComponent.isShowing || !current()) {
            finished()
            return
        }

        val (file, stamp, offset) = location
        val document = FileDocumentManager.getInstance().getDocument(file)
        if (!file.isValid || document == null || document.modificationStamp != stamp) {
            finished()
            notify(project, Unavailable.STALE.message())
            return
        }

        fun reportFailure(reason: String) {
            finished()
            log.info("Native C++ Show Usages: $reason for ${file.path}:$offset")
            notify(project, SlangBundle.message("cpp.usages.handoff.failed"))
        }

        val actions = ActionManager.getInstance()
        val action = actions.getAction(ShowUsagesAction.ID)
        if (action == null) {
            reportFailure("action is unavailable")
            return
        }

        val editors = FileEditorManagerEx.getInstanceEx(project)
        // CLion needs a registered file editor, but the Slang tab must remain selected.
        val wasOpen = editors.isFileOpen(file)
        fun closeBackgroundTab() {
            if (!wasOpen && !project.isDisposed && editors.isFileOpen(file) &&
                file !in editors.selectedFiles && document.modificationStamp == stamp) {
                editors.closeFile(file)
            }
        }

        fun showInTarget(target: Editor) {
            if (project.isDisposed || source.isDisposed || target.isDisposed || !source.contentComponent.isShowing || !current()) {
                closeBackgroundTab()
                finished()
                return
            }
            if (target.document.modificationStamp != stamp) {
                closeBackgroundTab()
                finished()
                notify(project, Unavailable.STALE.message())
                return
            }

            val factory = JBPopupFactory.getInstance()
            // Child-popup lookup includes descendants. Only check a second root if the C++ tab is in another window.
            val owners = listOfNotNull(root, SwingUtilities.getRootPane(target.contentComponent)).distinct()
            fun popups() = owners.flatMap { factory.getChildPopups(it) }

            val existing = popups().toSet()
            val position = if (slangPopup.isVisible) slangPopup.locationOnScreen else fallbackPosition
            val restore = hostPopupEditor(target, root.layeredPane, position)
            if (restore == null || !target.contentComponent.isShowing) {
                restore?.invoke()
                closeBackgroundTab()
                reportFailure("could not host the background editor")
                return
            }

            val deadline = System.nanoTime() + 8_000_000_000L
            val watcher = Timer(15, null)
            fun release() {
                target.putUserData(popupHost, null)
                restore()
                closeBackgroundTab()
            }

            fun failed(reason: String) {
                watcher.stop()
                release()
                reportFailure(reason)
            }

            watcher.addActionListener {
                if (project.isDisposed || source.isDisposed || target.isDisposed || !root.isShowing) {
                    watcher.stop()
                    release()
                    finished()
                    return@addActionListener
                }
                if (System.nanoTime() >= deadline) {
                    failed("no usages popup appeared")
                    return@addActionListener
                }
                val popup = popups().firstOrNull { it !== slangPopup && it !in existing && it.isVisibleUsagePopup() }
                    ?: return@addActionListener
                watcher.stop()
                popup.setLocation(Point(position))
                popup.moveToFitScreen()
                popup.addListener(object : JBPopupListener {
                    override fun onClosed(event: LightweightWindowEvent) {
                        // Selection of a usage can navigate after the popup closes.
                        ApplicationManager.getApplication().invokeLater({ release() }, ModalityState.any())
                    }
                })
                if (slangPopup.isVisible) {
                    slangPopup.cancel()
                }
                SlangViewButton.watch(source, popup, location, configuration)
                finished()
            }

            target.caretModel.moveToOffset(offset)
            target.putUserData(popupHost, true)
            watcher.start()
            // Like Find C++ Usages, dispatch immediately once the target editor is ready.
            actions.tryToExecute(action, null, target.contentComponent, ActionPlaces.UNKNOWN, true)
                .doWhenRejected { reason ->
                    if (watcher.isRunning) {
                        failed("IDE rejected the action: ${reason ?: "no reason provided"}")
                    }
                }
        }

        fun runWhenReady(target: Editor) {
            if (project.isDisposed || target.isDisposed) {
                closeBackgroundTab()
                finished()
            } else {
                editors.runWhenLoaded(target) { showInTarget(target) }
            }
        }

        val existing = openedTextEditor(editors, file)
        if (existing != null) {
            runWhenReady(existing)
            return
        }

        openBackgroundFileEditor(editors, file).whenCompleteAsync({ opened, failure ->
            val target = opened?.allEditors?.filterIsInstance<TextEditor>()?.firstOrNull()?.editor
            if (target == null) {
                closeBackgroundTab()
                reportFailure(failure?.message ?: "no text editor")
            } else {
                runWhenReady(target)
            }
        }, { task -> ApplicationManager.getApplication().invokeLater(task, ModalityState.nonModal()) })
    }
}

internal fun openedTextEditor(editors: FileEditorManagerEx, file: VirtualFile): Editor? =
    editors.getAllEditorList(file).asSequence()
        .filterIsInstance<TextEditor>()
        .map { it.editor }
        .firstOrNull { !it.isDisposed }
