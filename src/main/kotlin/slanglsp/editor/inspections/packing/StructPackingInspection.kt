package slanglsp.editor.inspections.packing

import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInsight.intention.HighPriorityAction
import com.intellij.codeInspection.BatchQuickFix
import com.intellij.codeInspection.CommonProblemDescriptor
import com.intellij.codeInspection.GlobalInspectionContext
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.IntentionAndQuickFixAction
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ex.ExternalAnnotatorBatchInspection
import com.intellij.codeInspection.options.OptPane
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.editor.documentation.BufferRevision
import slanglsp.editor.documentation.bufferRevision
import slanglsp.editor.inspections.BatchFixSummary
import slanglsp.editor.inspections.BatchInspectionResults
import slanglsp.editor.inspections.InspectionSuppressions
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator.Input
import slanglsp.editor.navigation.gpu.bufferDetails
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.validation.currentBuffers
import slanglsp.settings.project.ProjectSettings

/** Keep script detection for unconfigured projects. An explicit recipe fixes the compiler defaults. */
internal fun ShaderVariant.packingDefaults(target: PackingTarget, rowMajor: Boolean): PackingDefaults {
    val configured = !inheritProjectSettings || recordedFrom.isNotEmpty() ||
        matrixLayout != MatrixLayout.DEFAULT || this.target != ShaderOutput.SPIRV.id
    val layout = if (target == PackingTarget.AUTO && configured) {
        defaultPacking(this.target) ?: return unsupportedPacking
    } else {
        target
    }
    val rows = when (matrixLayout) {
        MatrixLayout.DEFAULT -> !configured && rowMajor
        MatrixLayout.ROW_MAJOR -> true
        MatrixLayout.COLUMN_MAJOR -> false
    }
    return PackingDefaults(setOf(layout), rows)
}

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

    override fun checkFile(
        file: PsiFile,
        context: GlobalInspectionContext,
        manager: InspectionManager,
    ): Array<ProblemDescriptor> {
        val descriptors = super<ExternalAnnotatorBatchInspection>.checkFile(file, context, manager)
        runReadActionBlocking { BatchInspectionResults.track(context, file, ID, descriptors) }
        return descriptors
    }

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
        private val variant: ShaderVariant,
        private val evidenceRevision: BufferRevision,
        val compiledOffsets: Map<Int, Map<BufferLayout, Map<String, Long>>>,
    ) {
        fun current(): Boolean = source.isCurrent() && usage?.dependenciesCurrent() != false &&
            tool.target == target && tool.rowMajor == rowMajor && tool.layoutHints == hints &&
            ProjectSettings.getInstance(source.file.project).isActive(variant) &&
            source.file.project.bufferRevision() == evidenceRevision &&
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
        val variant = ProjectSettings.getInstance(project).activeShaderVariant()
        val defaults = variant.packingDefaults(target, rowMajor)
        if (defaults.unsupported) return null
        val layout = defaults.targets.single()
        val buildStamp = if (layout == PackingTarget.AUTO) project.service<PackingBuilds>().revision else null
        val snapshot = try {
            val revision = project.service<ProjectSlangChanges>().projectRevision()
            project.service<PackingSources>().snapshot(revision, layout, defaults.rowMajor == true, buildStamp)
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
        val candidates = snapshot.plans(input.text, file, padding, hints && !input.batchOnly)
        val evidenceRevision = project.bufferRevision()
        val compiled = if (candidates.isEmpty()) null else runReadActionBlocking {
            if (input.file.isValid && input.source.isCurrent()) input.file.currentBuffers() else null
        }
        // Runtime evidence decorates a plan; it must never change plan equality or fix eligibility.
        val buffers = project.service<ResourceLinks>().observations(input.file.virtualFile?.path)?.buffers.orEmpty()
        val planned = if (compiled == null) emptySet() else candidates.mapTo(hashSetOf()) { it.name.startOffset }
        val observed = records.filter { it.name.start in buffers || it.name.start in planned }
        val offsets = observed.associate { record ->
            val names = record.members.map { field ->
                var end = field.offset
                while (end < input.text.length && Character.isJavaIdentifierPart(input.text[end])) end++
                input.text.substring(field.offset, end)
            }
            val layouts = types.layouts(types.key(record)).mapNotNull { layout ->
                val fields = types.fields(record, layout) ?: return@mapNotNull null
                layout to names.zip(layout.record(fields).offsets).toMap()
            }
            record.name.start to layouts.toMap()
        }
        val plans = if (compiled == null) candidates else candidates.filter { plan ->
            val uses = compiled.forStructure(plan.name.substring(input.text)) ?: return@filter false
            uses.all { use ->
                plan.savings.any { saving ->
                    saving.before == use.record.stride && offsets[plan.name.startOffset]?.get(saving.layout) == use.record.offsets()
                }
            }
        }
        return Result(input.source, usage, plans, tool, target, rowMajor, hints, buildStamp, variant, evidenceRevision, offsets)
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
            val static = when {
                plan.hint -> SlangBundle.message("packing.hint", savings)
                plan.canRepack -> savings
                else -> SlangBundle.message("packing.positional", savings)
            }
            val runtime = bufferDetails(file, plan.name.startOffset) { row ->
                val layouts = result.compiledOffsets[plan.name.startOffset].orEmpty()
                layouts.filterValues { it == row.offsets }.keys.map { layout ->
                    val saving = plan.savings.singleOrNull { it.layout == layout && it.before == row.stride }
                    if (saving == null) 0L else saving.before - saving.after
                }.distinct().singleOrNull()
            }
            val message = if (runtime.isEmpty()) static else (listOf(static) + runtime).joinToString("\n")
            val severity = if (plan.hint) HighlightSeverity.INFORMATION else HighlightSeverity.WEAK_WARNING
            val warning = holder.newAnnotation(severity, message).range(plan.name)
            if (plan.hint) warning.textAttributes(CodeInsightColors.INFORMATION_ATTRIBUTES)
            if (plan.canRepack) {
                warning.newFix(RepackStruct(result, plan)).range(actionRange).key(key).registerFix()
            }
            warning.create()
        }
    }
}

private class RepackStruct(
    private val result: StructPackingAnnotator.Result,
    private val plan: StructPacking.Plan,
) : IntentionAndQuickFixAction(), HighPriorityAction, BatchQuickFix {
    private val structName = plan.name.subSequence(result.source.document.charsSequence).toString()

    private data class Request(
        val descriptor: CommonProblemDescriptor,
        val fix: RepackStruct,
        val symbol: BatchFixSummary.Symbol,
    ) {
        fun currentPlan(
            verified: StructPackingAnnotator.Result,
            plans: Map<Int, StructPacking.Plan>,
        ): StructPacking.Plan? {
            val source = verified.source
            val offset = if (fix.result.source.stamp == source.stamp) {
                fix.plan.name.startOffset
            } else {
                val element = symbol.pointer?.element ?: return null
                if (!element.textMatches(symbol.name) || element.containingFile != source.file) return null
                element.textOffset
            }
            val current = plans[offset] ?: return null
            if (!current.canRepack || current.savings != fix.plan.savings) return null
            val suppressions = InspectionSuppressions.forDocument(source.document)
            if (suppressions.suppresses(source.document, offset, StructPackingInspection.ID)) return null
            return current
        }
    }

    override fun getFamilyName(): String = SlangBundle.message("packing.fix")

    override fun getName(): String = familyName

    override fun startInWriteAction(): Boolean = false

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        val source = result.source
        return file === source.file && file.isWritable && source.document.isWritable &&
            source.stamp == source.document.modificationStamp && !DumbService.isDumb(project)
    }

    override fun applyFix(project: Project, file: PsiFile?, editor: Editor?) {
        if (file == null || !isAvailable(project, editor, file)) return
        // A project edit can invalidate usage results while the highlight is still displayed.
        // Keep the action on the unchanged declaration; reverify before writing, off the EDT.
        if (result.current()) {
            applyCurrent(project, result, listOf(plan))
            return
        }
        project.service<EditorAnalysisTasks>().launch(name, compute = { refresh(file) }) { refreshed ->
            if (refreshed != null && refreshed.source.stamp == result.source.stamp && plan in refreshed.plans) {
                applyCurrent(project, refreshed, listOf(plan))
            }
        }
    }

    private fun refresh(file: PsiFile): StructPackingAnnotator.Result? {
        val annotator = StructPackingAnnotator()
        val input = runReadActionBlocking {
            if (!file.isValid) null else annotator.collectInformation(file)
        }
        return input?.let(annotator::doAnnotate)
    }

    override fun applyFix(
        project: Project,
        descriptors: Array<out CommonProblemDescriptor>,
        psiElementsToIgnore: MutableList<PsiElement>,
        refreshViews: Runnable?,
    ) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val requests = descriptors.mapNotNull { descriptor ->
            val fix = descriptor.fixes?.firstNotNullOfOrNull { it as? RepackStruct } ?: return@mapNotNull null
            val pointer = (descriptor as? ProblemDescriptor)?.psiElement
                ?.takeIf { it.isValid && it.textMatches(fix.structName) }?.let(SmartPointerManager::createPointer)
            Request(descriptor, fix, BatchFixSummary.Symbol(fix.structName, pointer))
        }
        if (requests.isEmpty()) return
        BatchInspectionResults.suppressPrematureSuccess(project)
        val tasks = project.service<EditorAnalysisTasks>()
        tasks.launchBatch(name) {
            val unresolved = mutableListOf<BatchFixSummary.Unresolved>()
            var applied = 0
            for ((file, group) in requests.groupBy { it.fix.result.source.file }) {
                val original = group.first().fix.result
                tasks.runStep(compute = {
                    if (runReadActionBlocking { original.current() }) original else refresh(file)
                }, onFailure = { failure ->
                    for (request in group) {
                        unresolved.add(BatchFixSummary.Unresolved(
                            request.symbol, failure.message ?: SlangBundle.message("batch.fix.unverified"),
                        ))
                    }
                }) { verified ->
                    val written = verified?.let { applyGroup(project, it, group) }.orEmpty()
                    for (request in group) {
                        if (request in written) {
                            applied++
                            BatchInspectionResults.resolve(request.descriptor)
                        } else {
                            unresolved.add(BatchFixSummary.Unresolved(request.symbol))
                        }
                    }
                }
            }
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed) {
                    if (applied == descriptors.size) refreshViews?.run()
                    BatchFixSummary.show(project, applied, unresolved)
                }
            }
        }
    }

    private fun applyGroup(
        project: Project,
        verified: StructPackingAnnotator.Result,
        group: List<Request>,
    ): Set<Request> {
        if (!verified.current()) return emptySet()
        val plans = verified.plans.associateBy { it.name.startOffset }
        val eligible = group.mapNotNull { request ->
            request.currentPlan(verified, plans)?.let { request to it }
        }.toMap()
        if (eligible.isEmpty() || !applyCurrent(project, verified, eligible.values.toList())) return emptySet()
        return eligible.keys
    }

    private fun applyCurrent(
        project: Project,
        verified: StructPackingAnnotator.Result,
        plans: List<StructPacking.Plan>,
    ): Boolean {
        val source = verified.source
        val rows = BatchInspectionResults.matching(
            source.file, StructPackingInspection.ID, plans.mapTo(hashSetOf()) { it.name.startOffset },
        )
        var written = false
        WriteCommandAction.runWriteCommandAction(project, SlangBundle.message("packing.command"), null, {
            if (!verified.current() || !source.file.isWritable || !source.document.isWritable ||
                DumbService.isDumb(project)
            ) return@runWriteCommandAction
            // Validate once per file. Each replacement changes the project revision and can shift later ranges.
            for (edit in plans.distinct().sortedByDescending { it.members.startOffset }) {
                repack(source.document, edit)
            }
            PsiDocumentManager.getInstance(project).commitDocument(source.document)
            written = true
        }, source.file)
        if (written) rows.forEach(BatchInspectionResults::resolve)
        return written
    }

    private fun repack(document: Document, edit: StructPacking.Plan) {
        if (document !is DocumentEx) {
            document.replaceString(edit.members.startOffset, edit.members.endOffset, edit.replacement)
            return
        }
        // Move declarations intact so pending inspections and carets follow the fields.
        // The unconsumed suffix contains only separators and deleted padding at the end.
        val markers = edit.declarations.map { document.createRangeMarker(it) }
        val originalLength = document.textLength
        var cursor = edit.members.startOffset
        try {
            for ((index, marker) in markers.withIndex()) {
                if (index != 0) {
                    if (!document.charsSequence.startsWith(edit.separator, cursor)) {
                        document.insertString(cursor, edit.separator)
                    }
                    cursor += edit.separator.length
                }
                val start = marker.startOffset
                val end = marker.endOffset
                if (start != cursor) document.moveText(start, end, cursor)
                cursor += end - start
            }
            val end = edit.members.endOffset + (document.textLength - originalLength)
            if (cursor < end) document.deleteString(cursor, end)
        } finally {
            markers.forEach { it.dispose() }
        }
    }
}
