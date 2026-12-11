package slanglsp.editor.inspections

import com.intellij.codeInspection.InspectionSuppressor
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.SuppressQuickFix
import com.intellij.codeInspection.SuppressionUtil
import com.intellij.modcommand.ModCommand
import com.intellij.modcommand.ModCommandQuickFix
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import slanglsp.SlangBundle
import slanglsp.editor.inspections.naming.InconsistentNamingInspection
import slanglsp.editor.inspections.packing.StructPackingInspection
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection

class SlangInspectionSuppressor : InspectionSuppressor {
    override fun isSuppressedFor(element: PsiElement, toolId: String): Boolean {
        if (!supports(toolId)) return false
        val document = element.committedDocument() ?: return false
        return InspectionSuppressions.forDocument(document).suppresses(document, element.textRange.startOffset, toolId)
    }

    override fun getSuppressActions(element: PsiElement?, toolId: String): Array<SuppressQuickFix> {
        if (element == null || !supports(toolId)) return SuppressQuickFix.EMPTY_ARRAY
        return arrayOf(SuppressInspectionFix(toolId, wholeFile = false), SuppressInspectionFix(toolId, wholeFile = true))
    }

    private fun supports(id: String): Boolean =
        id == InconsistentNamingInspection.ID || id == UnusedSymbolsInspection.ID || id == StructPackingInspection.ID
}

private class SuppressInspectionFix(private val id: String, private val wholeFile: Boolean) :
    ModCommandQuickFix(), SuppressQuickFix {
    override fun getFamilyName(): String =
        SlangBundle.message(if (wholeFile) "inspection.suppress.file" else "inspection.suppress.line")

    override fun isSuppressAll(): Boolean = false

    override fun isAvailable(project: Project, element: PsiElement): Boolean = edit(element) != null

    override fun perform(project: Project, descriptor: ProblemDescriptor): ModCommand {
        val element = descriptor.psiElement ?: return ModCommand.nop()
        val (offset, text) = edit(element) ?: return ModCommand.nop()
        return ModCommand.psiUpdate(element.containingFile) { _, updater ->
            updater.document.insertString(offset, text)
        }
    }

    private fun edit(element: PsiElement): Pair<Int, String>? {
        val document = element.committedDocument() ?: return null
        val offset = element.textRange.startOffset
        val suppressions = InspectionSuppressions.forDocument(document)
        if (wholeFile) {
            if (suppressions.suppressesFile(id)) return null
            return suppressions.appendOffset(null)?.let { it to ", $id" }
                ?: (0 to "//${SuppressionUtil.FILE_PREFIX}$NO_INSPECTION_TAG $id\n")
        }
        if (suppressions.suppresses(document, offset, id)) return null

        val line = document.getLineNumber(offset)
        val start = document.getLineStartOffset(line)
        val firstToken = element.containingFile.findElementAt(start)
        if (document.isContinuedLine(line) ||
            firstToken != null && firstToken !is PsiWhiteSpace && firstToken.textRange.startOffset < start) {
            return null // The insertion must not split a directive, comment, or string.
        }
        return suppressions.appendOffset(line)?.let { it to ", $id" } ?: run {
            val source = document.charsSequence
            var indentEnd = start
            while (indentEnd < offset && (source[indentEnd] == ' ' || source[indentEnd] == '\t')) {
                indentEnd++
            }
            val indent = source.subSequence(start, indentEnd)
            start to "$indent//$NO_INSPECTION_TAG $id\n"
        }
    }
}

private fun PsiElement.committedDocument(): Document? {
    val file = containingFile ?: return null
    val document = file.viewProvider.document ?: return null
    return document.takeIf { PsiDocumentManager.getInstance(project).isCommitted(it) }
}
