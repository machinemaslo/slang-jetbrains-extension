package slanglsp.build.validation

import com.intellij.analysis.problemsView.FileProblem
import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.analysis.problemsView.ProblemsProvider
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.icons.AllIcons
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import javax.swing.Icon
import slanglsp.SlangBundle.message
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ValidationMode
import slanglsp.server.nativeclient.DiagnosticNotifications

/** Retain failures in other translation units when a single shader is rebuilt. */
internal class ValidationProblems(override val project: Project) : ProblemsProvider {
    @Volatile private var rows = emptyMap<VirtualFile, List<Row>>()
    @Volatile private var inactive = emptyMap<VirtualFile, List<VariantError>>()

    private inner class Row(val diagnostic: ShaderDiagnostic, entries: String, variant: String, val active: Boolean) : FileProblem {
        override val provider: ProblemsProvider get() = this@ValidationProblems
        override val file: VirtualFile = checkNotNull(diagnostic.file)
        override val line = diagnostic.line - 1
        override val column = diagnostic.column - 1
        override val text = message("build.validation.issue", diagnostic.description(), entries, variant)
        override val icon: Icon get() = if (diagnostic.error) AllIcons.General.Error else AllIcons.General.Warning
    }

    fun variantErrors(file: VirtualFile) = inactive[file].orEmpty()

    fun diagnostics(file: VirtualFile): List<Pair<ShaderDiagnostic, String>> =
        rows[file].orEmpty().filter { it.active }.map { it.diagnostic to it.text }

    fun update(reports: List<ValidationReport>, config: BuildOptions) {
        val previous = rows
        val active = config.active
        val all = config.validation == ValidationMode.SAVE_ALL
        val grouped = linkedMapOf<Pair<ShaderDiagnostic, String>, MutableSet<String>>()
        val other = mutableMapOf<VirtualFile, MutableList<VariantError>>()
        for ((target, variant, state, result, _, explicit) in reports) {
            if (state != ValidationState.PASSED && state != ValidationState.FAILED) continue
            for (issue in result?.diagnostics.orEmpty()) {
                val file = issue.file?.takeIf { it.isValid } ?: continue
                if (variant == active || all) {
                    grouped.getOrPut(issue to variant.name) { linkedSetOf() }
                        .add("${target.file.path}: ${target.entry} [${target.stage}]")
                }
                if (variant != active && (explicit || all) && issue.error) {
                    other.getOrPut(file) { mutableListOf() }.add(VariantError(variant, issue))
                }
            }
        }
        val next = grouped.map { (key, entries) ->
            val (issue, name) = key
            Row(issue, entries.joinToString(), name, name == active.name)
        }.groupBy { it.file }.toMutableMap()
        val markers = (inactive.keys + other.keys).filter { inactive[it] != other[it] }
        inactive = other
        val changed = (previous.keys + next.keys).filterTo(mutableSetOf()) { file ->
            val before = previous[file]
            val after = next[file]
            if (before != null && after != null && before.size == after.size && before.indices.all {
                    before[it].active == after[it].active &&
                        before[it].diagnostic == after[it].diagnostic && before[it].text == after[it].text
                }
            ) {
                next[file] = before
                false
            } else {
                true
            }
        }
        if (changed.isEmpty() && markers.isEmpty()) return
        rows = next
        val collector = ProblemsCollector.getInstance(project)
        val daemon = DaemonCodeAnalyzer.getInstance(project)
        val manager = PsiManager.getInstance(project)
        for (file in changed) {
            previous[file]?.forEach(collector::problemDisappeared)
            next[file]?.forEach(collector::problemAppeared)
        }
        for (file in changed + markers) {
            if (file.isValid) manager.findFile(file)?.let { daemon.restart(it, this) }
        }
    }

    override fun dispose() {
        if (!project.isDisposed && rows.isNotEmpty()) {
            val collector = ProblemsCollector.getInstance(project)
            for (list in rows.values) list.forEach(collector::problemDisappeared)
        }
    }
}

private fun ShaderDiagnostic.description() = buildString {
    code?.let { append("[$it] ") }
    append(message)
    for (note in notes) {
        appendLine()
        note.file?.let { append("${it.path}:${note.line}:${note.column}: ") }
        note.code?.let { append("[$it] ") }
        append(note.message)
    }
}

internal fun Document.diagnosticOffset(line: Int, column: Int): Int? {
    if (line !in 1..lineCount) return null
    val start = getLineStartOffset(line - 1)
    return start + (column - 1).coerceIn(0, getLineEndOffset(line - 1) - start)
}

/** Highlight only the last published snapshot. Never run a compiler from an annotator. */
internal class ShaderValidationAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val file = element as? PsiFile ?: return
        val project = file.project
        val validation = project.getServiceIfCreated(ShaderValidation::class.java) ?: return
        val source = file.virtualFile ?: return
        val issues = validation.diagnostics(source)
        val errors = validation.variantErrors(source)
        if (issues.isEmpty() && errors.isEmpty()) return
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return
        if (errors.isNotEmpty()) annotateVariantErrors(file, document, errors, holder)
        val native = project.getServiceIfCreated(DiagnosticNotifications::class.java)
        for ((issue, text) in issues) {
            val line = issue.line - 1
            val start = document.diagnosticOffset(issue.line, issue.column) ?: continue
            if (native?.reports(document, line, issue.column - 1, issue.message) == true) continue
            val end = document.getLineEndOffset(line)
            val reportedEnd = if (issue.endLine != null && issue.endColumn != null) {
                document.diagnosticOffset(issue.endLine, issue.endColumn)
            } else null
            val range = reportedEnd?.takeIf { it > start }?.let { TextRange(start, it) }
                ?: file.findElementAt(start)?.textRange?.takeIf { it.startOffset == start && it.endOffset <= end }
                ?: TextRange(start, minOf(end, start + 1))
            val annotation = holder.newAnnotation(issue.severity, text).range(range)
            if (range.isEmpty) annotation.afterEndOfLine()
            annotation.create()
        }
    }
}
