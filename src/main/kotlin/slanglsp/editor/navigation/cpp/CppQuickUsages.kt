package slanglsp.editor.navigation.cpp

import com.intellij.codeInsight.hint.EditorHintListener
import com.intellij.find.actions.ShowUsagesAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.HintHint
import com.intellij.ui.LightweightHint
import java.awt.Point
import javax.swing.SwingUtilities
import javax.swing.Timer
import slanglsp.SlangBundle
import slanglsp.editor.navigation.UsagePopup
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.Lookup

internal object CppQuickUsages {
    private val log = Logger.getInstance(CppQuickUsages::class.java)
    private val popupHost = Key.create<Boolean>("slang.cpp.usages.popupHost")

    fun isPopupHost(editor: Editor): Boolean = editor.getUserData(popupHost) == true

    fun show(
        source: Editor,
        slangPopup: JBPopup?,
        fallbackPosition: Point,
        location: ReflectionLocation,
        mapping: Lookup.Mapped<*>,
        current: () -> Boolean,
        finished: () -> Unit = {},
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

            val position = slangPopup?.takeIf { it.isVisible }?.locationOnScreen ?: fallbackPosition
            val restore = hostPopupEditor(target, root.layeredPane, position)
            if (restore == null || !target.contentComponent.isShowing) {
                restore?.invoke()
                closeBackgroundTab()
                reportFailure("could not host the background editor")
                return
            }

            fun release() {
                target.putUserData(popupHost, null)
                restore()
                closeBackgroundTab()
            }

            target.caretModel.moveToOffset(offset)
            target.putUserData(popupHost, true)
            val name = cppIdentifier(document.immutableCharSequence, offset)
            val anchor = JBPopupFactory.getInstance().guessBestPopupLocation(target)
            val watch = UsagePopup.watch(
                target, anchor,
                onShown = { popup ->
                    // The native action anchors to the background C++ editor.
                    popup.setLocation(position)
                    popup.moveToFitScreen()
                    popup.addListener(object : JBPopupListener {
                        override fun onClosed(event: LightweightWindowEvent) {
                            // Native navigation may still be using the background editor.
                            ApplicationManager.getApplication().invokeLater({ release() }, ModalityState.any())
                        }
                    })
                    SlangViewButton.watch(source, popup, location, mapping.buildChoice)
                    finished()
                },
                clearHover = false,
                accepts = { popup -> name != null && SlangViewButton.title(popup, name) != null },
                onAbandoned = {
                    release()
                    finished()
                },
            ) ?: return
            var observing = true
            Disposer.register(watch) { observing = false }
            val application = ApplicationManager.getApplication()
            // A successful direct jump or native "no usages" hint can finish without a popup.
            fun finishWithoutPopup() {
                application.invokeLater({
                    if (observing) {
                        Disposer.dispose(watch)
                    }
                }, ModalityState.any())
            }
            project.messageBus.connect(watch).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (event.oldFile != event.newFile) {
                        finishWithoutPopup()
                    }
                }
            })
            application.messageBus.connect(watch).subscribe(EditorHintListener.TOPIC, object : EditorHintListener {
                override fun hintShown(editor: Editor, hint: LightweightHint, flags: Int, hintInfo: HintHint) {
                    if (editor === target) {
                        // Keep the temporary editor attached while its native result hint is visible.
                        hint.addHintListener { finishWithoutPopup() }
                    }
                }
            })

            if (slangPopup?.isVisible == true) {
                slangPopup.cancel()
            }
            fun dispatch(retryOnRejection: Boolean) {
                actions.tryToExecute(action, null, target.contentComponent, ActionPlaces.UNKNOWN, false)
                    .doWhenRejected { reason ->
                        if (!observing || project.isDisposed || target.isDisposed) {
                            return@doWhenRejected
                        }
                        if (retryOnRejection) {
                            // A cold C++ editor can be loaded before Nova can resolve its caret target.
                            val retry = Timer(250) {
                                val problem = project.service<ReflectionNavigation>().checkDocuments(mapping)
                                if (observing && problem == null && !target.isDisposed &&
                                    target.document.modificationStamp == stamp && target.caretModel.offset == offset) {
                                    dispatch(retryOnRejection = false)
                                } else if (observing) {
                                    Disposer.dispose(watch)
                                    problem?.let { notify(project, it.message()) }
                                }
                            }.apply { isRepeats = false }
                            Disposer.register(watch) { retry.stop() }
                            retry.start()
                        } else {
                            Disposer.dispose(watch)
                            log.info("Native C++ Show Usages: IDE rejected the action ($reason) for ${file.path}:$offset")
                            notify(project, SlangBundle.message("cpp.usages.handoff.failed"))
                        }
                    }
            }
            dispatch(retryOnRejection = true)
        }

        fun runWhenReady(target: Editor) {
            if (project.isDisposed || target.isDisposed) {
                closeBackgroundTab()
                finished()
            } else {
                editors.runWhenLoaded(target) {
                    withCurrentReflection(project, mapping, { reason ->
                        closeBackgroundTab()
                        finished()
                        reason?.let { notify(project, it.message()) }
                    }) { showInTarget(target) }
                }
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
