package slanglsp.editor.inlay

import com.intellij.codeInsight.hints.InlayHintsSettings
import com.intellij.codeInsight.hints.SettingsKey
import com.intellij.codeInsight.hints.declarative.DeclarativeInlayHintsSettings
import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.psi.PsiDocumentManager
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.AWTEvent
import java.awt.Font
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.geom.Rectangle2D
import java.beans.PropertyChangeListener
import javax.swing.SwingUtilities
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import slanglsp.editor.initializers.INITIALIZER_HINT_PROVIDER_ID
import slanglsp.editor.initializers.initializerHints
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.labelText
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.server.nativeclient.shouldShowSlangHint
import slanglsp.server.protocol.protocolOffset
import slanglsp.settings.project.ProjectSettings

internal class PushToHintStartup : ProjectActivity, DumbAware {
    override suspend fun execute(project: Project) {
        if (ProjectSettings.getInstance(project).pushToHintEnabled()) {
            project.service<PushToHint>()
        }
    }
}

/** Owns transient editor inlays so releasing Ctrl never waits for a daemon or LSP refresh. */
@Service(Service.Level.PROJECT)
internal class PushToHint(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val keyboard = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    private val focusListener = PropertyChangeListener {
        settingsChanged()
    }
    private val keys = HintModifier()
    private val inlays = mutableListOf<Inlay<*>>()
    private var editor: Editor? = null
    private var documentLifetime: Disposable? = null
    private var request: Job? = null
    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            scope.launch(Dispatchers.EDT) {
                if (editor?.document === event.document) {
                    hide()
                }
            }
        }
    }

    init {
        IdeEventQueue.getInstance().addDispatcher(object : IdeEventQueue.NonLockedEventDispatcher {
            override fun dispatch(e: AWTEvent): Boolean =
                e is KeyEvent && !project.isDisposed && onKeyEvent(e)
        }, this)
        keyboard.addPropertyChangeListener("focusOwner", focusListener)
    }

    private fun onKeyEvent(event: KeyEvent): Boolean {
        if (!ProjectSettings.getInstance(project).pushToHintEnabled()) {
            return false
        }
        return when (keys.update(event.id, event.keyCode, event.modifiersEx, event.`when`)) {
            HintModifier.Change.SHOW -> {
                val focus = keyboard.focusOwner ?: return false
                val target = EditorFactory.getInstance().editorList.firstOrNull {
                    it.project === project && !it.isDisposed && it.editorKind == EditorKind.MAIN_EDITOR &&
                        FileDocumentManager.getInstance().getFile(it.document)?.fileType === SlangFileType &&
                        SwingUtilities.isDescendingFrom(focus, it.contentComponent)
                } ?: return false
                show(target)
                true
            }
            HintModifier.Change.HIDE -> {
                val reservedRelease = editor != null && event.keyCode == KeyEvent.VK_CONTROL
                hide()
                reservedRelease
            }
            null -> false
        }
    }

    fun settingsChanged() {
        keys.reset()
        hide()
    }

    fun show(target: Editor) {
        hide()
        if (target.isDisposed || target.project !== project) {
            return
        }
        editor = target
        val document = target.document
        documentLifetime = Disposer.newDisposable().also { document.addDocumentListener(documentListener, it) }
        val stamp = document.modificationStamp
        request = scope.launch(Dispatchers.Default) {
            delay(120.milliseconds) // Don't flash hints when Ctrl is the start of a regular shortcut.
            val hints = collect(target, stamp)
            withContext(Dispatchers.EDT) {
                if (editor === target && !target.isDisposed && document.modificationStamp == stamp) {
                    target.inlayModel.execute(true) {
                        for (hint in hints) {
                            target.inlayModel.addInlineElement(hint.offset, !hint.parameter, HintRenderer(hint))?.let(inlays::add)
                        }
                    }
                }
            }
        }
    }

    fun hide() {
        request?.cancel()
        request = null
        val target = editor
        editor = null
        documentLifetime?.let(Disposer::dispose)
        documentLifetime = null
        if (target != null && !target.isDisposed && inlays.isNotEmpty()) {
            target.inlayModel.execute(true) {
                inlays.filter { it.isValid }.forEach(Disposer::dispose)
            }
        }
        inlays.clear()
    }

    @Suppress("UnstableApiUsage") // Transient hints honor the same global and language settings as native LSP inlays.
    private suspend fun collect(editor: Editor, stamp: Long): List<Hint> {
        val document = editor.document
        val snapshot = readAction {
            val file = PsiDocumentManager.getInstance(project).getPsiFile(document) ?: return@readAction null
            val virtualFile = file.virtualFile ?: return@readAction null
            if (file.language !== SlangLanguage.INSTANCE || !file.isValid || document.modificationStamp != stamp ||
                !InlayHintsSettings.instance().hintsEnabledGlobally()
            ) {
                return@readAction null
            }
            val fields = if (DeclarativeInlayHintsSettings.getInstance().isProviderEnabled(INITIALIZER_HINT_PROVIDER_ID) != false) {
                initializerHints(file).map { Hint(it.offset, "${it.name}:", parameter = true) }
            } else {
                emptyList()
            }
            Snapshot(virtualFile, document.immutableCharSequence, getLsp4jPosition(document, document.textLength), fields)
        } ?: return emptyList()
        val settings = ProjectSettings.getInstance(project).getState()
        if ((!settings.enableInlayHintsForParameterNames && !settings.enableInlayHintsForDeducedTypes) ||
            !InlayHintsSettings.instance().hintsShouldBeShown(lspInlayHints, SlangLanguage.INSTANCE)
        ) {
            return snapshot.fields
        }
        val client = runningSlangClient(project)?.takeIf { it.descriptor.isSupportedFile(snapshot.file) } ?: return snapshot.fields
        val identifier = client.getDocumentIdentifier(snapshot.file)
        val remote = try {
            withTimeoutOrNull(1500.milliseconds) {
                val params = InlayHintParams(identifier, Range(Position(0, 0), snapshot.end))
                client.sendRequest { it.textDocumentService.inlayHint(params) }
            }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.debug("On-demand Slang inlay hints unavailable", failure)
            emptyList()
        }
        return readAction {
            if (document.modificationStamp != stamp) {
                return@readAction emptyList()
            }
            val converted = remote.mapNotNull { hint ->
                val parameter = hint.kind == InlayHintKind.Parameter
                if (parameter && !settings.enableInlayHintsForParameterNames ||
                    !parameter && !settings.enableInlayHintsForDeducedTypes
                ) {
                    return@mapNotNull null
                }
                val label = hint.labelText()?.lineSequence()?.firstOrNull()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val offset = document.protocolOffset(hint.position)
                if (shouldShowSlangHint(snapshot.source, offset, hint)) {
                    Hint(offset, label, parameter, hint.paddingLeft == true, hint.paddingRight == true)
                } else {
                    null
                }
            }
            // Prefer source-backed labels at initializer slots, as in the regular providers.
            (snapshot.fields + converted).distinctBy { it.offset to it.parameter }
        }
    }

    override fun dispose() {
        keyboard.removePropertyChangeListener("focusOwner", focusListener)
        if (SwingUtilities.isEventDispatchThread()) {
            hide()
        } else {
            SwingUtilities.invokeLater { hide() }
        }
    }

    private data class Snapshot(
        val file: VirtualFile,
        val source: CharSequence,
        val end: Position,
        val fields: List<Hint>,
    )

    private data class Hint(
        val offset: Int,
        val text: String,
        val parameter: Boolean,
        val paddingLeft: Boolean = false,
        val paddingRight: Boolean = false,
    )

    private class HintRenderer(private val hint: Hint) : EditorCustomElementRenderer {
        override fun calcWidthInPixels(inlay: Inlay<*>): Int {
            val editor = inlay.editor
            val textWidth = editor.contentComponent.getFontMetrics(font(editor)).stringWidth(hint.text)
            val left = if (hint.paddingLeft) 2 else 0
            val right = if (hint.paddingRight) 2 else 0
            return textWidth + JBUI.scale(6 + left + right)
        }

        override fun paint(inlay: Inlay<*>, graphics: Graphics2D, target: Rectangle2D, textAttributes: TextAttributes) {
            val editor = inlay.editor
            val attributes = editor.colorsScheme.getAttributes(
                if (hint.parameter) DefaultLanguageHighlighterColors.INLINE_PARAMETER_HINT
                else DefaultLanguageHighlighterColors.INLAY_DEFAULT,
            )
            val copy = graphics.create() as Graphics2D
            try {
                copy.font = font(editor)
                val metrics = copy.fontMetrics
                val x = target.x.toInt() + JBUI.scale(if (hint.paddingLeft) 2 else 0)
                val y = target.y.toInt() + (target.height.toInt() - metrics.height) / 2
                attributes?.backgroundColor?.let {
                    copy.color = it
                    copy.fillRoundRect(x, y, metrics.stringWidth(hint.text) + JBUI.scale(6), metrics.height, JBUI.scale(5), JBUI.scale(5))
                }
                copy.color = attributes?.foregroundColor ?: UIUtil.getContextHelpForeground()
                copy.drawString(hint.text, x + JBUI.scale(3), y + metrics.ascent)
            } finally {
                copy.dispose()
            }
        }

        private fun font(editor: Editor): Font {
            val editorFont = editor.colorsScheme.getFont(EditorFontType.PLAIN)
            val base = if (EditorSettingsExternalizable.getInstance().isUseEditorFontInInlays) editorFont else UIUtil.getLabelFont()
            return base.deriveFont((editorFont.size2D - 1f).coerceAtLeast(1f))
        }
    }

    private companion object {
        val logger = Logger.getInstance(PushToHint::class.java)
    }
}

@Suppress("UnstableApiUsage") // Matches the native LSP inlay provider's settings key.
private val lspInlayHints = SettingsKey<Unit>("lsp.inlay.hints")

internal class HintModifier {
    enum class Change { SHOW, HIDE }

    private var controlDown = false
    private var pressedAt: Long? = null
    private var releasedAt: Long? = null
    private var showing = false

    fun update(event: Int, key: Int, modifiers: Int, time: Long): Change? {
        if (event == KeyEvent.KEY_PRESSED && (key != KeyEvent.VK_CONTROL || modifiers and otherModifiers != 0)) {
            pressedAt = null
            releasedAt = null
            return stopShowing()
        }
        if (key != KeyEvent.VK_CONTROL) {
            return null
        }
        if (event == KeyEvent.KEY_RELEASED && controlDown) {
            controlDown = false
            releasedAt = pressedAt?.takeIf { time - it in 0..doublePressMillis }?.let { time }
            pressedAt = null
            return stopShowing()
        }
        if (event == KeyEvent.KEY_PRESSED && !controlDown) {
            controlDown = true
            val firstRelease = releasedAt
            releasedAt = null
            if (firstRelease != null && time - firstRelease in 0..doublePressMillis) {
                showing = true
                return Change.SHOW
            }
            pressedAt = time
        }
        return null
    }

    private fun stopShowing(): Change? {
        val change = Change.HIDE.takeIf { showing }
        showing = false
        return change
    }

    fun reset() {
        controlDown = false
        pressedAt = null
        releasedAt = null
        showing = false
    }

    private companion object {
        const val doublePressMillis = 500L
        const val otherModifiers = InputEvent.ALT_DOWN_MASK or InputEvent.ALT_GRAPH_DOWN_MASK or
            InputEvent.META_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK
    }
}
