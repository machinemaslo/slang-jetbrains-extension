package slanglsp.highlighting

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.MarkupModelEx
import com.intellij.openapi.editor.ex.RangeHighlighterEx
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.impl.event.MarkupModelListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.MarkupEditorFilter
import com.intellij.openapi.editor.markup.MarkupEditorFilterFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import slanglsp.build.validation.SourceDiagnostics
import slanglsp.language.SlangFileType

internal class DiagnosticEditorListener : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor
        val project = editor.project ?: return
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        if (file.fileType === SlangFileType) {
            project.service<DiagnosticMarkup>().watch(editor)
            if (editor.editorKind == EditorKind.MAIN_EDITOR && file.isInLocalFileSystem) {
                project.service<SourceDiagnostics>()
            }
            if (editor.editorKind == EditorKind.DIFF && file.isInLocalFileSystem) {
                project.service<SemanticHighlighting>().diffOpened(editor, file)
            }
        }
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        if (event.editor.editorKind == EditorKind.DIFF) {
            event.editor.project?.getServiceIfCreated(SemanticHighlighting::class.java)?.diffClosed(event.editor)
        }
        event.editor.project?.getServiceIfCreated(DiagnosticMarkup::class.java)?.unwatch(event.editor)
    }
}

/** Keep live diagnostics in the editor without saving their presentation alone to disk. */
@Service(Service.Level.PROJECT)
internal class DiagnosticMarkup : Disposable {
    private val watchers = mutableMapOf<Editor, Disposable>()

    fun watch(editor: Editor) {
        val model = DocumentMarkupModel.forDocument(editor.document, editor.project, true) as? MarkupModelEx ?: return
        val lifetime = Disposer.newDisposable(this, "Slang editor diagnostic markup")
        watchers[editor] = lifetime
        model.addMarkupModelListener(lifetime, object : MarkupModelListener {
            override fun afterAdded(highlighter: RangeHighlighterEx) = update(highlighter)

            override fun attributesChanged(
                highlighter: RangeHighlighterEx,
                renderersChanged: Boolean,
                fontStyleOrColorChanged: Boolean,
            ) = update(highlighter)
        })
        model.allHighlighters.filterIsInstance<RangeHighlighterEx>().forEach(::update)
    }

    fun unwatch(editor: Editor) {
        watchers.remove(editor)?.let(Disposer::dispose)
    }

    override fun dispose() {
        watchers.clear()
    }

    private fun update(mark: RangeHighlighterEx) {
        val filter = mark.editorFilter
        if (filter !== MarkupEditorFilter.EMPTY && filter !== liveDiagnostic && filter !== restoredDiagnostic) {
            return
        }

        val target = when {
            !mark.isDiagnosticRange() -> MarkupEditorFilter.EMPTY
            // Older disk entries have a range and styling but no tooltip or analysis result.
            mark.errorStripeTooltip == null -> restoredDiagnostic
            else -> liveDiagnostic
        }
        if (filter !== target) {
            mark.editorFilter = target
        }
    }
}

// JetBrains only persists highlights with the default filter. The platform-owned inverse
// shows live diagnostics in every editor without leaving a plugin object on the markup.
private val restoredDiagnostic = MarkupEditorFilterFactory.createNotFilter(MarkupEditorFilter.EMPTY)
private val liveDiagnostic = MarkupEditorFilterFactory.createNotFilter(restoredDiagnostic)

private fun RangeHighlighterEx.isDiagnosticRange(): Boolean =
    layer == HighlighterLayer.ERROR || layer == HighlighterLayer.WARNING || layer == HighlighterLayer.WEAK_WARNING ||
        textAttributesKey == CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES
