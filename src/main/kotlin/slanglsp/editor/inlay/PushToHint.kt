package slanglsp.editor.inlay

import com.intellij.codeInsight.hints.InlayHintsSettings
import com.intellij.codeInsight.hints.SettingsKey
import com.intellij.codeInsight.hints.declarative.DeclarativeInlayHintsSettings
import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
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
import java.lang.ref.WeakReference
import javax.swing.SwingUtilities
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import slanglsp.editor.initializers.INITIALIZER_HINT_PROVIDER_ID
import slanglsp.editor.initializers.initializerHints
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.server.nativeclient.LiveSourceRevisions
import slanglsp.server.nativeclient.NativeInlayRequests
import slanglsp.server.nativeclient.labelText
import slanglsp.server.nativeclient.shouldShowSlangParameterHint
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
        UIUtil.invokeLaterIfNeeded { resetActivation() }
    }
    private val keys = HintModifier()
    private val inlays = mutableListOf<Inlay<*>>()
    private var editor: Editor? = null
    private var documentLifetime: Disposable? = null
    private var request: Job? = null
    // Published and cleared on the EDT. Collection uses a background read action to check the revision.
    @Volatile private var prepared: PreparedHints? = null

    init {
        IdeEventQueue.getInstance().addDispatcher(object : IdeEventQueue.NonLockedEventDispatcher {
            override fun dispatch(e: AWTEvent): Boolean =
                e is KeyEvent && !project.isDisposed && onKeyEvent(e)
        }, this)
        keyboard.addPropertyChangeListener("focusOwner", focusListener)
        ProjectSettings.getInstance(project).onChange(this, ::settingsChanged)

        listenForInlaySettingsChanges()
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    if (prepared?.revision?.url == file.url) {
                        prepared = null
                    }
                    val activeFile = editor?.document?.let { FileDocumentManager.getInstance().getFile(it) }
                    if (activeFile == file) {
                        resetActivation()
                    }
                }
            },
        )
        EditorFactory.getInstance().addEditorFactoryListener(object : EditorFactoryListener {
            override fun editorReleased(event: EditorFactoryEvent) {
                val closed = event.editor
                if (closed.project !== project) {
                    return
                }
                if (prepared?.belongsTo(closed.document) == true) {
                    prepared = null
                }
                if (editor === closed) {
                    resetActivation()
                }
            }
        }, this)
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

    private fun settingsChanged() {
        UIUtil.invokeLaterIfNeeded {
            prepared = null
            resetActivation()
        }
    }

    @Suppress("UnstableApiUsage") // Transient inlays need the IDE's settings event to clear an active preview.
    private fun listenForInlaySettingsChanges() {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            InlayHintsSettings.INLAY_SETTINGS_CHANGED,
            object : InlayHintsSettings.SettingsListener {
                override fun settingsChanged() = this@PushToHint.settingsChanged()
            },
        )
    }

    private fun resetActivation() {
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
        documentLifetime = Disposer.newDisposable().also { lifetime ->
            document.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    scope.launch(Dispatchers.EDT) {
                        if (documentLifetime === lifetime) {
                            hide()
                        }
                    }
                }
            }, lifetime)
        }
        val stamp = document.modificationStamp
        request = scope.launch(Dispatchers.Default) {
            delay(120.milliseconds) // Don't flash hints when Ctrl is the start of a regular shortcut.
            collect(target, stamp) { hints ->
                if (editor === target) {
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
    private fun hintSettings(): HintSettings? {
        val inlays = InlayHintsSettings.instance()
        val projectSettings = ProjectSettings.getInstance(project)
        if (!projectSettings.pushToHintEnabled() || !inlays.hintsEnabledGlobally()) {
            return null
        }
        val settings = projectSettings.state
        val parameter = settings.enableInlayHintsForParameterNames
        val type = settings.enableInlayHintsForDeducedTypes
        return HintSettings(
            DeclarativeInlayHintsSettings.getInstance().isProviderEnabled(INITIALIZER_HINT_PROVIDER_ID) != false,
            (parameter || type) && inlays.hintsShouldBeShown(lspInlayHints, SlangLanguage.INSTANCE),
            parameter,
            type,
        )
    }

    internal suspend fun collect(target: Editor, stamp: Long, render: (List<Hint>) -> Unit = {}): List<Hint> {
        val document = target.document
        val input = readAction { capture(target, stamp) } ?: return emptyList()
        val result = prepared?.takeIf { it.matches(document, input) }
            ?: prepare(target, stamp, input)
            ?: return emptyList()

        return withContext(Dispatchers.EDT) {
            // This dispatcher holds the write-intent lock through the freshness check and rendering.
            val current = capture(target, stamp)
            if (current == null || !result.matches(document, current)) {
                return@withContext emptyList()
            }
            if (result.complete) {
                prepared = result
            }
            render(result.hints)
            result.hints
        }
    }

    private fun capture(target: Editor, stamp: Long): HintInput? {
        val document = target.document
        if (project.isDisposed || target.isDisposed || target.project !== project || document.modificationStamp != stamp) {
            return null
        }
        val settings = hintSettings() ?: return null
        val manager = PsiDocumentManager.getInstance(project)
        val file = manager.getPsiFile(document)?.takeIf { it.isValid && it.language === SlangLanguage.INSTANCE } ?: return null
        val virtualFile = file.virtualFile?.takeIf { it.isValid } ?: return null
        val live = if (settings.remote) project.service<NativeInlayRequests>().capture(virtualFile, document) else null
        val revision = HintRevision(
            virtualFile.url, stamp, file.modificationStamp, manager.isCommitted(document), settings, live?.workspace,
        )
        return HintInput(file, virtualFile, revision, live)
    }

    private suspend fun prepare(target: Editor, stamp: Long, input: HintInput): PreparedHints? {
        val reply = input.live?.let { project.service<NativeInlayRequests>().inEditor(input.virtualFile, it) }
        return readAction {
            val current = capture(target, stamp)?.takeIf { it.virtualFile == input.virtualFile } ?: return@readAction null
            val remote = reply?.takeIf { current.live == input.live }
            val hints = prepareHints(current.file, target.document, current.revision.settings, remote)
            // A missing reply from a live client leaves the local hints usable and the next activation free to retry.
            PreparedHints(target.document, current, hints, complete = current.live == null || remote != null)
        }
    }

    private fun prepareHints(file: PsiFile, document: Document, settings: HintSettings, reply: List<InlayHint>?): List<Hint> {
        val fields = if (settings.initializers) {
            initializerHints(file).map { Hint(it.offset, "${it.name}:", parameter = true) }
        } else {
            emptyList()
        }
        if (!settings.remote) {
            return fields
        }
        val source = document.immutableCharSequence
        val converted = reply.orEmpty().mapNotNull { hint ->
            ProgressManager.checkCanceled()
            val parameter = hint.kind == InlayHintKind.Parameter
            if (parameter && !settings.parameter || !parameter && !settings.type) {
                return@mapNotNull null
            }
            val text = hint.labelText() ?: return@mapNotNull null
            val label = text.lineSequence().first().takeIf(String::isNotBlank) ?: return@mapNotNull null
            val offset = document.protocolOffset(hint.position)
            if (parameter && !shouldShowSlangParameterHint(source, offset, text)) {
                return@mapNotNull null
            }
            Hint(offset, label, parameter, hint.paddingLeft == true, hint.paddingRight == true)
        }
        // Prefer source-backed labels at initializer slots, as in the regular providers.
        return (fields + converted).distinctBy { it.offset to it.parameter }
    }

    override fun dispose() {
        keyboard.removePropertyChangeListener("focusOwner", focusListener)
        UIUtil.invokeLaterIfNeeded {
            prepared = null
            hide()
        }
    }

    private data class HintSettings(val initializers: Boolean, val remote: Boolean, val parameter: Boolean, val type: Boolean)

    private data class HintRevision(
        val url: String,
        val stamp: Long,
        val psiStamp: Long,
        val committed: Boolean,
        val settings: HintSettings,
        val workspace: LiveSourceRevisions.WorkspaceRevision?,
    )

    private class HintInput(
        val file: PsiFile,
        val virtualFile: VirtualFile,
        val revision: HintRevision,
        val live: NativeInlayRequests.Revision?,
    )

    private class PreparedHints(document: Document, input: HintInput, val hints: List<Hint>, val complete: Boolean) {
        val revision = input.revision

        // The key compares identities without keeping an editor buffer or server client alive.
        private val document = WeakReference(document)
        private val client = input.live?.inputs?.client?.let(::WeakReference)

        fun belongsTo(document: Document): Boolean = this.document.get() === document

        fun matches(document: Document, input: HintInput): Boolean =
            belongsTo(document) && client?.get() === input.live?.inputs?.client && revision == input.revision
    }

    internal data class Hint(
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

        @Suppress("UnusedParameters") // The hint kind selects its own editor color scheme attributes.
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
        if (event == KeyEvent.KEY_PRESSED && (key != KeyEvent.VK_CONTROL || modifiers and OTHER_MODIFIERS != 0)) {
            pressedAt = null
            releasedAt = null
            return stopShowing()
        }
        if (key != KeyEvent.VK_CONTROL) {
            return null
        }
        if (event == KeyEvent.KEY_RELEASED && controlDown) {
            controlDown = false
            releasedAt = pressedAt?.takeIf { time - it in 0..DOUBLE_PRESS_MILLIS }?.let { time }
            pressedAt = null
            return stopShowing()
        }
        if (event == KeyEvent.KEY_PRESSED && !controlDown) {
            controlDown = true
            val firstRelease = releasedAt
            releasedAt = null
            if (firstRelease != null && time - firstRelease in 0..DOUBLE_PRESS_MILLIS) {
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
        const val DOUBLE_PRESS_MILLIS = 500L
        const val OTHER_MODIFIERS = InputEvent.ALT_DOWN_MASK or InputEvent.ALT_GRAPH_DOWN_MASK or
            InputEvent.META_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK
    }
}
