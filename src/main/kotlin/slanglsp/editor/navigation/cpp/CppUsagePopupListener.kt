package slanglsp.editor.navigation.cpp

import com.intellij.find.actions.ShowUsagesAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.MouseShortcut
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.util.Locale
import javax.swing.SwingUtilities
import slanglsp.editor.navigation.UsagePopup
import slanglsp.language.SlangFileType
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.supportsCppReflection

/** Attaches the view switch to native usages popups opened through the IDE's actions. */
internal class CppUsagePopupListener : AnActionListener, EditorMouseListener {
    override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
        if (!supportsCppReflection()) {
            return
        }
        val id = ActionManager.getInstance().getId(action)
        if (id != ShowUsagesAction.ID && id != IdeActions.ACTION_GOTO_DECLARATION) {
            return
        }
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        if (id == ShowUsagesAction.ID && FileDocumentManager.getInstance().getFile(editor.document)?.fileType === SlangFileType) {
            val offset = event.getData(CommonDataKeys.CARET)?.offset ?: editor.caretModel.offset
            val (name, attach) = runReadActionBlocking {
                val file = event.getData(CommonDataKeys.PSI_FILE) ?: return@runReadActionBlocking null
                val declaration = slangIdentifierAt(file, offset) ?: return@runReadActionBlocking null
                CppViewButton.prepare(editor, declaration)?.let { declaration.text to it }
            } ?: return
            val anchor = JBPopupFactory.getInstance().guessBestPopupLocation(editor)
            UsagePopup.watch(
                editor, anchor, attach,
                clearHover = false,
                accepts = { CppViewButton.title(it, name) != null },
            )
            return
        }
        val mouse = event.inputEvent as? MouseEvent
        // Prefer the original editor press. Some keymaps dispatch navigation through the action system instead.
        val offset = if (id == IdeActions.ACTION_GOTO_DECLARATION && mouse != null) {
            if (UsagePopup.isWatching(editor)) {
                return
            }
            val point = SwingUtilities.convertPoint(mouse.component, mouse.point, editor.contentComponent)
            if (!editor.contentComponent.contains(point)) {
                return
            }
            editor.logicalPositionToOffset(editor.xyToLogicalPosition(point))
        } else {
            event.getData(CommonDataKeys.CARET)?.offset ?: editor.caretModel.offset
        }
        watch(editor, offset)
    }

    override fun mousePressed(event: EditorMouseEvent) {
        if (!supportsCppReflection() || event.area != EditorMouseEventArea.EDITING_AREA || !event.isOverText) {
            return
        }
        val shortcut = cppPopupMouseShortcut(event.mouseEvent) ?: return
        val keymap = KeymapManager.getInstance().activeKeymap
        val actionIds = keymap.getActionIds(shortcut)
        if (IdeActions.ACTION_GOTO_DECLARATION in actionIds || ShowUsagesAction.ID in actionIds) {
            watch(event.editor, event.offset)
        }
    }

    private fun watch(editor: Editor, offset: Int) {
        val project = editor.project ?: return
        // CppQuickUsages attaches its own link with the visible editor as the return anchor.
        if (project.isDisposed || editor.isDisposed || CppQuickUsages.isPopupHost(editor) || !editor.contentComponent.isShowing) {
            return
        }
        val document = editor.document
        val file = FileDocumentManager.getInstance().getFile(document) ?: return
        if (!file.isInLocalFileSystem || file.extension?.lowercase(Locale.ROOT) !in cppExtensions) {
            return
        }

        val identifier = cppIdentifier(document.immutableCharSequence, offset) ?: return
        val location = ReflectionLocation(file, document.modificationStamp, offset, document.getLineNumber(offset) + 1)
        val anchor = JBPopupFactory.getInstance().guessBestPopupLocation(editor)
        log.debug("Slang View: watching C++ declaration candidate at offset $offset")
        UsagePopup.watch(
            editor, anchor, { popup -> SlangViewButton.watch(editor, popup, location) },
            clearHover = false,
            accepts = { popup -> SlangViewButton.title(popup, identifier) != null },
        )
    }

    private companion object {
        val log = Logger.getInstance("#slanglsp.cpp.usage.timing")
    }
}

private val cppExtensions = setOf(
    "h", "hh", "hpp", "hxx", "h++", "ipp", "inl", "tpp", "c", "cc", "cpp", "cxx", "c++", "cu", "cuh", "ixx", "cppm", "m", "mm",
)

internal fun cppPopupMouseShortcut(mouse: MouseEvent): MouseShortcut? {
    if (mouse.button != MouseEvent.BUTTON1 || mouse.clickCount != 1) {
        return null
    }
    val modifiers = mouse.modifiersEx and InputEvent.BUTTON1_DOWN_MASK.inv()
    return if (modifiers == 0) null else MouseShortcut(mouse.button, modifiers, mouse.clickCount)
}
