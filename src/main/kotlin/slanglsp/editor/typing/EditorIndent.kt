package slanglsp.editor.typing

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project

internal object EditorIndent {
    fun adjustLine(project: Project?, editor: Editor, line: Int) {
        adjustLines(project!!, editor, line..line)
    }

    fun adjustLines(project: Project, editor: Editor, lines: IntRange) {
        val edits = EditorIndentProvider().edits(project, editor, lines)
        // All offsets refer to the same snapshot. Start at the end so earlier offsets stay valid.
        for ((start, end, indent) in edits.asReversed()) {
            editor.document.replaceString(start, end, indent)
        }
    }
}

internal fun indentationWidth(text: CharSequence, start: Int, tabSize: Int): Int {
    var width = 0
    for (offset in start until text.length) {
        when (text[offset]) {
            ' ' -> width++
            '\t' -> width = (width / tabSize + 1) * tabSize
            else -> break
        }
    }
    return width
}
