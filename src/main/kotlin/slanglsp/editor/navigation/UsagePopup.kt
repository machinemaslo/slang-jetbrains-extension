package slanglsp.editor.navigation

import com.intellij.codeInsight.navigation.CtrlMouseHandler2
import com.intellij.ide.DataManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.util.PopupUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.ui.awt.RelativePoint
import com.intellij.usages.UsageView
import com.intellij.util.ui.StartupUiUtil
import java.awt.AWTEvent
import java.awt.Window
import java.awt.event.ComponentEvent
import java.awt.event.MouseEvent
import javax.swing.RootPaneContainer
import javax.swing.SwingUtilities
import javax.swing.Timer

internal object UsagePopup {
    private val pending = Key.create<Disposable>("slang.usagePopup.pending")

    fun isWatching(editor: Editor): Boolean = editor.getUserData(pending) != null

    fun watch(
        editor: Editor,
        anchor: RelativePoint,
        onShown: ((JBPopup) -> Unit)?,
        clearHover: Boolean = true,
        accepts: (JBPopup) -> Boolean = { true },
        onAbandoned: () -> Unit = {},
    ): Disposable? {
        editor.getUserData(pending)?.let(Disposer::dispose)
        val project = editor.project
        if (project == null || project.isDisposed || editor.isDisposed || !editor.contentComponent.isShowing) {
            onAbandoned()
            return null
        }

        val owner = PopupUtil.getOwner(anchor.component) ?: anchor.component
        val stamp = editor.document.modificationStamp
        val caretOffset = editor.caretModel.offset
        val watch = Disposer.newDisposable("Slang Show Usages popup observation")
        Disposer.register(project.service<UsagePopupLifetime>(), watch)
        editor.putUserData(pending, watch)

        var active = true
        var matched = false
        // A native search with one result can finish without ever showing a popup.
        val expiry = Timer(8_000) { Disposer.dispose(watch) }.apply { isRepeats = false }
        Disposer.register(watch) {
            active = false
            expiry.stop()
            if (editor.getUserData(pending) === watch) {
                editor.putUserData(pending, null)
            }
            if (!matched) {
                onAbandoned()
            }
        }

        StartupUiUtil.addAwtListener(AWTEvent.COMPONENT_EVENT_MASK, watch) { event ->
            val window = (event as? ComponentEvent)?.component as? Window
            if (event.id != ComponentEvent.COMPONENT_SHOWN || window !is RootPaneContainer) {
                return@addAwtListener
            }
            val popup = window.rootPane.getClientProperty(JBPopup.KEY) as? JBPopup ?: return@addAwtListener
            val popupOwner = popup.owner ?: return@addAwtListener
            if (popupOwner !== owner && !SwingUtilities.isDescendingFrom(popupOwner, editor.component)) {
                return@addAwtListener
            }
            if (!active || editor.isDisposed || project.isDisposed || !editor.contentComponent.isShowing ||
                editor.document.modificationStamp != stamp || (clearHover && editor.caretModel.offset != caretOffset)) {
                if (active) {
                    Disposer.dispose(watch)
                }
                return@addAwtListener
            }
            if (popup.isDisposed || !popup.isVisibleUsagePopup() || !accepts(popup)) {
                return@addAwtListener
            }

            matched = true
            Disposer.dispose(watch)
            if (clearHover) {
                clearEditorHover(editor)
                // The pointer may cross more editor text with Ctrl/Cmd held on its way into the popup.
                StartupUiUtil.addAwtListener(AWTEvent.MOUSE_EVENT_MASK, popup) { input ->
                    if (input is MouseEvent && input.id == MouseEvent.MOUSE_ENTERED &&
                        SwingUtilities.isDescendingFrom(input.component, popup.content)) {
                        clearEditorHover(editor)
                    }
                }
            }
            onShown?.invoke(popup)
        }

        expiry.start()
        return watch
    }

    internal fun clearEditorHover(editor: Editor) {
        if (editor.isDisposed) {
            return
        }
        val handler = editor.project?.getServiceIfCreated(CtrlMouseHandler2::class.java) ?: return
        // Moving the mouse while Ctrl/Cmd is still held can restore the underline after the
        // navigation click. Once the popup takes focus the editor no longer sees the key release.
        // Invoke only the hover handler's cleanup, not a mouse event on the editor itself.
        val release = MouseEvent(
            editor.contentComponent, MouseEvent.MOUSE_RELEASED, System.currentTimeMillis(), 0, 0, 0, 1, false,
            MouseEvent.BUTTON1,
        )
        handler.mouseReleased(EditorMouseEvent(editor, release, EditorMouseEventArea.EDITING_AREA))
    }
}

@Service(Service.Level.PROJECT)
internal class UsagePopupLifetime : Disposable {
    override fun dispose() {}
}

private fun JBPopup.isVisibleUsagePopup(): Boolean =
    isVisible && content.isShowing &&
        DataManager.getInstance().getDataContext(content).getData(UsageView.USAGE_VIEW_SETTINGS_KEY) != null
