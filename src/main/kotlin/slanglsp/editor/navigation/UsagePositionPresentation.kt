package slanglsp.editor.navigation

import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.psi.PsiDocumentManager
import com.intellij.usages.TextChunk
import com.intellij.usages.UsageInfo2UsageAdapter
import com.intellij.usageView.UsageInfo
import java.awt.Font
import javax.swing.Icon
import slanglsp.SlangBundle

internal class UsagePositionPresentation(usage: UsageInfo, private val symbolIcon: Icon? = null) : UsageInfo2UsageAdapter(usage) {
    public override fun computeIcon(): Icon? = symbolIcon ?: super.computeIcon()

    public override fun computeText(): Array<TextChunk> {
        val chunks = super.computeText()
        val file = usageInfo.file ?: return chunks
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return chunks
        val offset = navigationOffset
        if (chunks.isEmpty() || offset !in 0 until document.textLength) {
            return chunks
        }

        val line = document.getLineNumber(offset)
        val column = offset - document.getLineStartOffset(line)
        val position = SlangBundle.message("symbol.usages.position", line.toString(), column.toString())
        // The native results renderer uses the first chunk as the line-number cell.
        val attributes = chunks[0].attributes.clone()
        attributes.fontType = attributes.fontType or Font.ITALIC
        chunks[0] = TextChunk(attributes, position)

        // The platform marks the usage ranges in bold, including merged matches on the same line.
        val plain = TextAttributes()
        val bold = TextAttributes().apply { fontType = Font.BOLD }
        for (index in 1 until chunks.size) {
            val chunk = chunks[index]
            val style = if (chunk.attributes.fontType and Font.BOLD != 0) bold else plain
            chunks[index] = TextChunk(style, chunk.text)
        }
        return chunks
    }
}
