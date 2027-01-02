package slanglsp.build.validation

import com.intellij.analysis.problemsView.FileProblem
import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.analysis.problemsView.ProblemsProvider
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.icons.AllIcons
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import javax.swing.Icon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.server.nativeclient.DiagnosticNotifications

internal class ValidationHighlights(
    val diagnostics: List<Pair<ShaderDiagnostic, String>>,
    val errors: List<VariantError>,
)

/** Retain failures in other translation units when a single shader is rebuilt. */
internal class ValidationProblems(override val project: Project) : ProblemsProvider {
    private class Snapshot(
        val rows: Map<VirtualFile, List<Row>>,
        val highlights: Map<VirtualFile, ValidationHighlights>,
        val current: () -> Boolean = { false },
    )

    @Volatile private var snapshot = Snapshot(emptyMap(), emptyMap())

    private inner class Row(
        val diagnostic: ShaderDiagnostic,
        val entries: String,
        val variant: String,
        val active: Boolean,
    ) : FileProblem, Navigatable {
        override val provider: ProblemsProvider get() = this@ValidationProblems
        override val file: VirtualFile = checkNotNull(diagnostic.file)
        override val line = diagnostic.line - 1
        override val column = diagnostic.column - 1
        private val summary = diagnostic.diagnosticText()
        override val text = message("build.validation.issue", summary.substringBefore('\n'), entries, variant)
        override val description: String? = summary.takeIf { '\n' in it }
        val details = if (description == null) text else message("build.validation.issue", summary, entries, variant)
        override val icon: Icon get() = if (diagnostic.error) AllIcons.General.Error else AllIcons.General.Warning

        override fun canNavigate(): Boolean {
            val published = snapshot
            return !project.isDisposed && file.isValid && published.current() && this in published.rows[file].orEmpty()
        }

        override fun canNavigateToSource() = canNavigate()

        override fun navigate(requestFocus: Boolean) {
            if (!canNavigate()) return
            val descriptor = OpenFileDescriptor(project, file, line, column)
            val editor = FileEditorManager.getInstance(project).openTextEditor(descriptor, requestFocus) ?: return
            if (!canNavigate()) return
            val range = editor.document.diagnosticRange(diagnostic) ?: return
            editor.selectionModel.setSelection(range.startOffset, range.endOffset)
        }
    }

    fun highlights(file: VirtualFile) = snapshot.takeIf { it.current() }?.highlights?.get(file)

    /** One collectLatest producer. Group, localize and diff on its background dispatcher. */
    suspend fun update(
        reports: List<ValidationReport>,
        config: BuildOptions,
        timing: ((Long, String) -> Unit)? = null,
        revision: Long = 0,
        current: () -> Boolean,
    ) {
        val previous = snapshot
        val context = currentCoroutineContext()
        val active = config.active
        val all = config.validation == ValidationMode.SAVE_ALL
        val grouped = linkedMapOf<Pair<ShaderDiagnostic, ShaderVariant>, MutableSet<String>>()
        val other = mutableMapOf<VirtualFile, MutableSet<VariantError>>()
        for ((target, variant, state, result, _, explicit) in reports) {
            context.ensureActive()
            if (result == null || result.diagnostics.isEmpty()) continue
            if (state != ValidationState.PASSED && state != ValidationState.FAILED) continue
            val selected = variant == active
            if (!selected && !explicit && !all) continue
            for (issue in result.diagnostics) {
                context.ensureActive()
                val file = issue.file?.takeIf { it.isValid } ?: continue
                grouped.getOrPut(issue to variant) { linkedSetOf() }
                    .add("${target.file.path}: ${target.entry} [${target.stage}]")
                if (!selected && issue.error) {
                    other.getOrPut(file) { linkedSetOf() }.add(VariantError(variant, issue))
                }
            }
        }
        val next = mutableMapOf<VirtualFile, MutableList<Row>>()
        for ((key, entries) in grouped) {
            context.ensureActive()
            val (issue, variant) = key
            val file = checkNotNull(issue.file)
            val list = next.getOrPut(file) { mutableListOf() }
            val labels = entries.joinToString()
            val selected = variant == active
            val before = previous.rows[file]?.getOrNull(list.size)
            list.add(before?.takeIf {
                it.active == selected && it.variant == variant.name && it.entries == labels && it.diagnostic == issue
            } ?: Row(issue, labels, variant.name, selected))
        }
        val changed = mutableSetOf<VirtualFile>()
        val restart = mutableSetOf<VirtualFile>()
        val highlights = mutableMapOf<VirtualFile, ValidationHighlights>()
        val files = buildSet {
            addAll(previous.highlights.keys)
            addAll(next.keys)
            addAll(other.keys)
        }
        for (file in files) {
            context.ensureActive()
            val before = previous.rows[file]
            val after = next[file]
            val same = before == after
            if (!same) changed.add(file)
            val old = previous.highlights[file]
            val errors = other[file].orEmpty().toList()
            if (same && old != null && old.errors == errors) {
                highlights[file] = old
                continue
            }
            val diagnostics = after.orEmpty().mapNotNull { if (it.active) it.diagnostic to it.details else null }
            if (old?.diagnostics.orEmpty() != diagnostics || old?.errors.orEmpty() != errors) restart.add(file)
            if (after == null && errors.isEmpty()) continue
            highlights[file] = ValidationHighlights(diagnostics, errors)
        }
        if (changed.isEmpty() && restart.isEmpty() && next.isEmpty()) return
        timing?.invoke(revision, "grouping")
        withContext(Dispatchers.EDT) {
            currentCoroutineContext().ensureActive()
            if (project.isDisposed || !current()) return@withContext
            timing?.invoke(revision, "edtQueue")
            snapshot = Snapshot(next, highlights, current)
            if (changed.isEmpty() && restart.isEmpty()) {
                timing?.invoke(revision, "edt")
                return@withContext
            }
            val collector = ProblemsCollector.getInstance(project)
            val daemon = DaemonCodeAnalyzer.getInstance(project)
            val manager = PsiManager.getInstance(project)
            for (file in changed) {
                previous.rows[file]?.forEach(collector::problemDisappeared)
                next[file]?.forEach(collector::problemAppeared)
            }
            for (file in restart) {
                if (file.isValid) manager.findFile(file)?.let { daemon.restart(it, this@ValidationProblems) }
            }
            timing?.invoke(revision, "edt")
        }
    }

    override fun dispose() {
        val rows = snapshot.rows
        snapshot = Snapshot(emptyMap(), emptyMap())
        if (!project.isDisposed && rows.isNotEmpty()) {
            val collector = ProblemsCollector.getInstance(project)
            for (list in rows.values) list.forEach(collector::problemDisappeared)
        }
    }
}

private fun ShaderDiagnostic.diagnosticText() = buildString {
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

private fun Document.diagnosticRange(issue: ShaderDiagnostic, file: PsiFile? = null): TextRange? {
    val start = diagnosticOffset(issue.line, issue.column) ?: return null
    if (issue.endLine != null && issue.endColumn != null) {
        val end = diagnosticOffset(issue.endLine, issue.endColumn)
        if (end != null && end > start) return TextRange(start, end)
    }
    val limit = getLineEndOffset(issue.line - 1)
    if (start == limit) return TextRange(start, start)
    val text = immutableCharSequence
    if (text[start].isJavaIdentifierStart()) {
        var end = start + 1
        while (end < limit && text[end].isJavaIdentifierPart()) end++
        return TextRange(start, end)
    }
    return file?.findElementAt(start)?.textRange?.takeIf { it.startOffset == start && it.endOffset <= limit }
        ?: TextRange.from(start, 1)
}

/** Highlight only the last published snapshot. Never run a compiler from an annotator. */
internal class ShaderValidationAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val file = element as? PsiFile ?: return
        val project = file.project
        val source = file.virtualFile ?: return
        val live = project.getServiceIfCreated(SourceDiagnostics::class.java)?.issues(source).orEmpty()
        val highlights = project.getServiceIfCreated(ShaderValidation::class.java)?.highlights(source)
        val issues = highlights?.diagnostics.orEmpty()
        val errors = highlights?.errors.orEmpty()
        if (issues.isEmpty() && errors.isEmpty() && live.isEmpty()) return
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return
        if (errors.isNotEmpty()) annotateVariantErrors(file, document, errors, holder)
        val native = project.getServiceIfCreated(DiagnosticNotifications::class.java)
        fun show(issue: ShaderDiagnostic, text: String) {
            if (native?.reports(document, issue) == true) return
            val range = document.diagnosticRange(issue, file) ?: return
            val annotation = holder.newAnnotation(issue.severity, text).range(range)
            if (range.isEmpty) annotation.afterEndOfLine()
            annotation.create()
        }
        for ((issue, text) in issues) show(issue, text)
        for (issue in live) {
            if (issues.none { it.first == issue }) show(issue, issue.diagnosticText())
        }
    }
}
