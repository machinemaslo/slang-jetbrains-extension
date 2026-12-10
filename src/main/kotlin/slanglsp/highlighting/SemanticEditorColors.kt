package slanglsp.highlighting

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile

/** Owns only the additional syntax colors, shared by split editors of the same document. Runs on the EDT. */
internal class SemanticEditorColors(private val project: Project) {
    data class Revision(val environment: Long, val project: Long?, val external: Long?) {
        fun matches(current: Revision): Boolean = environment == current.environment &&
            (project == null || project == current.project) && (external == null || external == current.external)
    }

    private class Painted(val document: Document, val stamp: Long, val url: String) {
        var revision: Revision? = null
        val marks = mutableMapOf<TextRange, RangeHighlighter>()
    }

    private val painted = mutableMapOf<VirtualFile, Painted>()

    fun isPainted(file: VirtualFile, document: Document, revision: Revision): Boolean {
        val current = painted[file] ?: return false
        val atPaint = current.revision ?: return false
        return current.document === document && current.stamp == document.modificationStamp &&
            current.url == file.url && atPaint.matches(revision)
    }

    fun publish(file: VirtualFile, document: Document, revision: Revision, colors: Map<TextRange, TextAttributesKey>) {
        val stamp = document.modificationStamp
        val previous = painted[file]
        val current = if (previous?.document === document && previous.stamp == stamp && previous.url == file.url) {
            previous
        } else {
            clear(file)
            Painted(document, stamp, file.url).also { painted[file] = it }
        }
        val model = DocumentMarkupModel.forDocument(document, project, true)
        val existing = current.marks.iterator()
        while (existing.hasNext()) {
            val (range, mark) = existing.next()
            if (!mark.isValid || colors[range] != mark.textAttributesKey) {
                if (mark.isValid) model.removeHighlighter(mark)
                existing.remove()
            }
        }
        for ((range, color) in colors) {
            if (range !in current.marks) {
                current.marks[range] = model.addRangeHighlighter(
                    color, range.startOffset, range.endOffset, HighlighterLayer.ADDITIONAL_SYNTAX, HighlighterTargetArea.EXACT_RANGE,
                )
            }
        }
        current.revision = revision
    }

    fun clearEdited(file: VirtualFile) {
        val current = painted[file] ?: return
        if (current.stamp != current.document.modificationStamp) clear(file)
    }

    fun clear(file: VirtualFile) {
        val current = painted.remove(file) ?: return
        val model = DocumentMarkupModel.forDocument(current.document, project, false)
        for (mark in current.marks.values) {
            if (mark.isValid) model.removeHighlighter(mark)
        }
    }

    fun clear() {
        for (file in painted.keys.toList()) clear(file)
    }
}
