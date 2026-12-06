package slanglsp.language

import com.intellij.openapi.editor.event.DocumentEvent

/** The old and new ranges share a start, with identical text on either side. */
internal data class SourceEdit(val start: Int, val oldEnd: Int, val newEnd: Int) {
    constructor(event: DocumentEvent) : this(
        event.offset, event.offset + event.oldLength, event.offset + event.newLength,
    )

    fun then(next: SourceEdit): SourceEdit {
        val end = maxOf(newEnd, next.oldEnd)
        return SourceEdit(minOf(start, next.start), end - (newEnd - oldEnd), end + (next.newEnd - next.oldEnd))
    }
}
