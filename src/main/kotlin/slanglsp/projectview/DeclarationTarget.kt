package slanglsp.projectview

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.util.TextRange
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import slanglsp.analysis.hasSourceName

/** A tree can outlive its source snapshot. Smart ranges track even uncommitted document edits. */
internal class DeclarationTarget(file: PsiFile, offset: Int, private val name: String) : Navigatable {
    private val pointer = SmartPointerManager.getInstance(file.project)
        .createSmartPsiFileRangePointer(file, TextRange.from(offset, name.length))

    private fun currentOffset(): Int? {
        if (pointer.project.isDisposed) return null
        val file = pointer.virtualFile?.takeIf { it.isValid } ?: return null
        val range = pointer.range ?: return null
        if (range.endOffset - range.startOffset != name.length) return null
        val document = FileDocumentManager.getInstance().getCachedDocument(file)
        if (document != null && !document.immutableCharSequence.hasSourceName(range.startOffset, name)) return null
        return range.startOffset
    }

    override fun canNavigate(): Boolean = currentOffset() != null

    override fun canNavigateToSource(): Boolean = canNavigate()

    override fun navigate(requestFocus: Boolean) {
        val offset = currentOffset() ?: return
        OpenFileDescriptor(pointer.project, pointer.virtualFile, offset).navigate(requestFocus)
    }
}
