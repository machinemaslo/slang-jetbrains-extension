package slanglsp.editor.inspections.packing

import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInsight.intention.HighPriorityAction
import com.intellij.codeInspection.IntentionAndQuickFixAction
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ex.ExternalAnnotatorBatchInspection
import com.intellij.codeInspection.options.OptPane
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.editor.inspections.InspectionSuppressions
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator.Input
import java.io.IOException

class StructPackingInspection : LocalInspectionTool(), ExternalAnnotatorBatchInspection {
    @JvmField
    var target = PackingTarget.AUTO

    @JvmField
    var rowMajor = false

    @JvmField
    var layoutHints = false

    override fun getOptionsPane(): OptPane = OptPane.pane(
        OptPane.dropdown("target", SlangBundle.message("packing.target"), PackingTarget::class.java) {
            when (it) {
                PackingTarget.AUTO -> SlangBundle.message("packing.auto")
                PackingTarget.VULKAN -> "Vulkan (std430 / std140)"
                PackingTarget.SCALAR -> "-fvk-use-scalar-layout"
                PackingTarget.C -> "-fvk-use-c-layout"
                PackingTarget.DIRECTX -> "DirectX (DXIL / -fvk-use-dx-layout)"
            }
        },
        OptPane.checkbox("rowMajor", SlangBundle.message("packing.row.major")),
        OptPane.checkbox("layoutHints", SlangBundle.message("packing.hints")),
    )

    override fun getShortName(): String = ID

    companion object {
        const val ID = "SlangStructPacking"
    }
}

internal class StructPackingAnnotator : ExternalAnnotator<Input, StructPackingAnnotator.Result>() {
    class Result(
        val source: UnusedSymbolsAnnotator.Source,
        private val usage: UnusedSymbolsAnnotator.Result?,
        val plans: List<StructPacking.Plan>,
        private val tool: StructPackingInspection,
        private val target: PackingTarget,
        private val rowMajor: Boolean,
        private val hints: Boolean,
        private val buildStamp: Long?,
    ) {
        fun current(): Boolean = source.isCurrent() && usage?.dependenciesCurrent() != false &&
            tool.target == target && tool.rowMajor == rowMajor && tool.layoutHints == hints &&
            (buildStamp == null || source.file.project.service<PackingBuilds>().revision == buildStamp)
    }

    override fun getPairedBatchInspectionShortName(): String = StructPackingInspection.ID

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? =
        if (hasErrors) null else collect(file, batch = false)

    override fun collectInformation(file: PsiFile): Input? = collect(file, batch = true)

    private fun collect(file: PsiFile, batch: Boolean): Input? {
        val project = file.project
        val virtualFile = file.virtualFile ?: return null
        if (DumbService.isDumb(project) || !ProjectFileIndex.getInstance(project).isInContent(virtualFile)) return null
        val key = HighlightDisplayKey.find(StructPackingInspection.ID) ?: return null
        if (!InspectionProfileManager.getInstance(project).currentProfile.isToolEnabled(key, file)) return null
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return null
        if (!document.charsSequence.contains("struct") ||
            InspectionSuppressions.forDocument(document).suppressesFile(StructPackingInspection.ID)
        ) return null
        return Input(file, document, document.text, batch)
    }

    override fun doAnnotate(input: Input): Result? = input.refreshForAnalysis()?.let(::analyze)

    private fun analyze(input: Input): Result? {
        val project = input.file.project
        val tool = runReadActionBlocking {
            val profile = InspectionProfileManager.getInstance(project).currentProfile
            profile.getUnwrappedTool(StructPackingInspection.ID, input.file) as? StructPackingInspection
        } ?: return null
        val target = tool.target
        val rowMajor = tool.rowMajor
        val hints = tool.layoutHints
        val buildStamp = if (target == PackingTarget.AUTO) project.service<PackingBuilds>().revision else null
        val snapshot = try {
            val revision = project.service<ProjectSlangChanges>().projectRevision()
            project.service<PackingSources>().snapshot(revision, target, rowMajor, buildStamp)
        } catch (_: IOException) {
            return null
        }
        val file = snapshot.files[input.file.virtualFile] ?: return null
        val types = snapshot.types
        val records = file.records.filter { it.movable && types.layouts(types.key(it)).isNotEmpty() }
        if (records.isEmpty()) return null
        // Implicit alignment gaps need no project reference search.
        val usage = if (records.any { it.members.any(Member::padding) }) {
            UnusedSymbolsAnnotator().doAnnotate(input)
        } else null
        val padding = usage?.unused.orEmpty().filter { it.isPadding }.mapTo(hashSetOf()) { it.range.startOffset }
        if (!input.source.isCurrent()) return null
        val plans = snapshot.plans(input.text, file, padding, hints && !input.batchOnly)
        return Result(input.source, usage, plans, tool, target, rowMajor, hints, buildStamp)
    }

    override fun apply(file: PsiFile, result: Result?, holder: AnnotationHolder) {
        if (result == null || !result.current()) return
        val key = HighlightDisplayKey.find(StructPackingInspection.ID) ?: return
        val source = result.source
        val suppressions = InspectionSuppressions.forDocument(source.document)
        for (plan in result.plans) {
            if (suppressions.suppresses(source.document, plan.name.startOffset, StructPackingInspection.ID)) continue
            val line = source.document.getLineNumber(plan.name.startOffset)
            val actionRange = if (holder.isBatchMode) plan.name else {
                TextRange(source.document.getLineStartOffset(line), plan.name.endOffset)
            }
            val savings = plan.savings.joinToString("; ") {
                SlangBundle.message("packing.warning", it.layout.label, it.before, it.after, it.before - it.after)
            }
            val message = when {
                plan.hint -> SlangBundle.message("packing.hint", savings)
                plan.canRepack -> savings
                else -> SlangBundle.message("packing.positional", savings)
            }
            val severity = if (plan.hint) HighlightSeverity.INFORMATION else HighlightSeverity.WEAK_WARNING
            val warning = holder.newAnnotation(severity, message).range(plan.name)
            if (plan.hint) warning.textAttributes(CodeInsightColors.INFORMATION_ATTRIBUTES)
            if (plan.canRepack) {
                warning.newFix(RepackStruct(result, plan, holder.isBatchMode)).range(actionRange).key(key).registerFix()
            }
            warning.create()
        }
    }
}

private class RepackStruct(
    private val result: StructPackingAnnotator.Result,
    private val plan: StructPacking.Plan,
    private val batch: Boolean,
) : IntentionAndQuickFixAction(), HighPriorityAction {
    override fun getFamilyName(): String = SlangBundle.message("packing.fix")

    override fun getName(): String = familyName

    override fun startInWriteAction(): Boolean = batch

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        val source = result.source
        return file === source.file && file.isWritable && source.document.isWritable &&
            source.stamp == source.document.modificationStamp && !DumbService.isDumb(project) &&
            (!batch || result.current())
    }

    override fun applyFix(project: Project, file: PsiFile?, editor: Editor?) {
        if (file == null || !isAvailable(project, editor, file)) return
        if (batch) {
            replaceMembers()
            return
        }
        // A project edit can invalidate usage results while the highlight is still displayed.
        // Keep the action on the unchanged declaration; reverify before writing, off the EDT.
        if (result.current()) {
            applyCurrent(project, result)
            return
        }
        project.service<EditorAnalysisTasks>().launch(name, compute = {
            val annotator = StructPackingAnnotator()
            val input = runReadActionBlocking {
                if (!file.isValid) null else annotator.collectInformation(file)
            }
            input?.let(annotator::doAnnotate)
        }) { refreshed ->
            if (refreshed != null && plan in refreshed.plans) applyCurrent(project, refreshed)
        }
    }

    private fun applyCurrent(project: Project, verified: StructPackingAnnotator.Result) {
        WriteCommandAction.runWriteCommandAction(project, SlangBundle.message("packing.command"), null, {
            if (verified.current() && verified.source.stamp == result.source.stamp) replaceMembers()
        }, result.source.file)
    }

    private fun replaceMembers() {
        result.source.document.replaceString(plan.members.startOffset, plan.members.endOffset, plan.replacement)
    }
}
