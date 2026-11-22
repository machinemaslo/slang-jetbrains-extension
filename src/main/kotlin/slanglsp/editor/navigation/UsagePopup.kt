package slanglsp.editor.navigation

import com.intellij.codeInsight.navigation.CtrlMouseHandler2
import com.intellij.ide.DataManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Key
import com.intellij.ui.awt.RelativePoint
import com.intellij.usages.UsageView
import com.intellij.util.ui.StartupUiUtil
import java.awt.AWTEvent
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities
import javax.swing.Timer

internal object UsagePopup {
    private val pending = Key.create<Timer>("slang.usagePopup.pending")
    private val log = Logger.getInstance("#slanglsp.cpp.usage.timing")

    fun isWatching(editor: Editor): Boolean = editor.getUserData(pending)?.isRunning == true

    fun watch(
        editor: Editor,
        anchor: RelativePoint,
        onShown: ((JBPopup) -> Unit)?,
        clearHover: Boolean = true,
        accepts: (JBPopup) -> Boolean = { true },
    ) {
        editor.getUserData(pending)?.stop()
        editor.putUserData(pending, null)
        val project = editor.project ?: return
        if (!editor.contentComponent.isShowing) {
            return
        }

        // JBPopup.show uses the normalized component, not the original editor component.
        val owners = if (clearHover) {
            listOf(anchor.component)
        } else {
            listOfNotNull(
                anchor.component,
                editor.contentComponent,
                editor.component,
                SwingUtilities.getRootPane(editor.contentComponent),
                SwingUtilities.getWindowAncestor(editor.contentComponent),
            ).distinct()
        }
        val factory = JBPopupFactory.getInstance()
        fun popups() = owners.flatMap { factory.getChildPopups(it) }
        val existing = popups().toSet()
        val stamp = editor.document.modificationStamp
        val caretOffset = editor.caretModel.offset
        val deadline = System.nanoTime() + 4_000_000_000L

        // Show Usages is asynchronous and may navigate directly instead of creating a popup.
        val watcher = Timer(50) { event ->
            val timer = event.source as Timer
            fun stop() {
                timer.stop()
                editor.putUserData(pending, null)
            }

            if (editor.isDisposed || project.isDisposed || !editor.contentComponent.isShowing ||
                (clearHover && editor.caretModel.offset != caretOffset) ||
                editor.document.modificationStamp != stamp || System.nanoTime() >= deadline) {
                stop()
                if (!clearHover) {
                    log.debug("Slang View: no matching usage popup before the watcher ended")
                }
                return@Timer
            }

            val popup = popups().firstOrNull { it !in existing && it.isVisibleUsagePopup() && accepts(it) }
                ?: return@Timer
            stop()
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

        editor.putUserData(pending, watcher)
        watcher.start()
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

internal fun JBPopup.isVisibleUsagePopup(): Boolean =
    isVisible && content.isShowing &&
        DataManager.getInstance().getDataContext(content).getData(UsageView.USAGE_VIEW_SETTINGS_KEY) != null
