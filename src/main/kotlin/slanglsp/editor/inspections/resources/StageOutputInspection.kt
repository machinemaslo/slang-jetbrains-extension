package slanglsp.editor.inspections.resources

import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.find.findUsages.PsiElement2UsageTargetAdapter
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.usageView.UsageInfo
import com.intellij.usages.FindUsagesProcessPresentation
import com.intellij.usages.UsageSearcher
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import slanglsp.SlangBundle.message
import slanglsp.editor.navigation.UsagePositionPresentation
import slanglsp.language.CodeToken
import slanglsp.language.isAsciiIdentifier

private val outputType = Regex("(float|half|int|uint)[1-4]?")

internal class StageOutputInspection : ShaderSourceInspection() {
    override fun getShortName() = "SlangStageOutput"

    override fun select(findings: ShaderFindings) = findings.stageOutputs.mapValues { it.value.semantic }

    override fun description(argument: String) = message("inspection.stage.output.problem", argument)

    override fun navigation(file: PsiFile, findings: ShaderFindings, token: CodeToken): LocalQuickFix =
        ShowConflictingOutputs(file.modificationStamp, findings.stageOutputs.getValue(token).semantic)
}

private class ShowConflictingOutputs(private val stamp: Long, private val semantic: String) : LocalQuickFix {
    override fun getFamilyName() = message("inspection.stage.output.show")
    override fun startInWriteAction() = false
    override fun availableInBatchMode() = false

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val element = descriptor.psiElement ?: return
        val file = element.containingFile ?: return
        if (file.modificationStamp != stamp) return
        val pointer = SmartPointerManager.createPointer(element)
        val presentation = UsageViewPresentation().apply {
            searchString = semantic
            tabText = message("inspection.stage.output.results", semantic)
            tabName = tabText
            isMergeDupLinesAvailable = false
            isNonCodeUsageAvailable = false
        }
        val searcher = UsageSearcher { processor ->
            val rows = runReadActionBlocking {
                val current = pointer.element ?: return@runReadActionBlocking emptyList()
                val source = current.containingFile ?: return@runReadActionBlocking emptyList()
                val conflict = shaderFindings(source).stageOutputs.entries.singleOrNull { (token, output) ->
                    token.start == current.textOffset && output.semantic == semantic
                }?.value ?: return@runReadActionBlocking emptyList()
                conflict.sites().map { token ->
                    ProgressManager.checkCanceled()
                    UsagePositionPresentation(UsageInfo(source, token.start, token.end))
                }
            }
            for (row in rows) {
                ProgressManager.checkCanceled()
                if (!processor.process(row)) break
            }
        }
        UsageViewManager.getInstance(project).searchAndShowUsages(
            arrayOf(PsiElement2UsageTargetAdapter(file, false)), { searcher },
            FindUsagesProcessPresentation(presentation), presentation, null,
        )
    }
}

internal class OutputConflict(val semantic: String) {
    private val groups = linkedSetOf<Outputs>()
    private val repeated = linkedSetOf<CodeToken>()

    fun include(outputs: Outputs) {
        groups.add(outputs)
        for ((record, sites) in outputs.records) {
            if (record.fields(semantic).isEmpty()) continue
            groups.add(record)
            if (sites.size > 1) repeated.addAll(sites)
        }
    }

    fun sites(): List<CodeToken> = buildSet {
        for (group in groups) addAll(group.fields(semantic))
        addAll(repeated)
    }.sortedBy { it.start }
}

internal fun stageOutputs(declarations: List<ShaderDeclaration>): Map<CodeToken, OutputConflict> {
    val records = mutableMapOf<String, Outputs?>()
    val entries = mutableListOf<List<CodeToken>>()
    for (declaration in declarations) {
        ProgressManager.checkCanceled()
        val body = declaration.body ?: continue
        val header = declaration.header
        if (header.word(0) == "struct" && header.size == 2) {
            val name = header[1].text
            records[name] = if (name in records) null else body.outputFields()
        } else if (header.word(0) == "[" && header.word(1) == "shader" && header.word(2) == "(" &&
            header.word(4) == ")" && header.word(5) == "]"
        ) {
            entries.add(header)
        }
    }
    return buildMap {
        for (entry in entries) {
            ProgressManager.checkCanceled()
            // Slang can assign distinct locations to repeated SV_Target semantics and
            // already diagnoses duplicate depth outputs. These built-ins have a single destination.
            val semantic = when (entry[3].text) {
                "\"vertex\"" -> "SV_Position"
                "\"fragment\"" -> "SV_Coverage"
                else -> continue
            }
            val outputs = entry.subList(6, entry.size).outputs(records) ?: continue
            val duplicate = outputs.duplicate(semantic) ?: continue
            getOrPut(duplicate) { OutputConflict(semantic) }.include(outputs)
        }
    }
}

/** Keep shared records by reference. Expand their fields only when the user opens Find. */
internal class Outputs {
    private val positions = mutableListOf<CodeToken>()
    private val coverage = mutableListOf<CodeToken>()
    private val firstPositions = mutableListOf<CodeToken>()
    private val firstCoverage = mutableListOf<CodeToken>()
    val records = mutableMapOf<Outputs, MutableList<CodeToken>>()

    fun fields(semantic: String): List<CodeToken> = if (semantic == "SV_Position") positions else coverage

    fun add(token: CodeToken) {
        when {
            token.text.equals("SV_Position", ignoreCase = true) -> {
                positions.add(token)
                if (firstPositions.size < 2) firstPositions.add(token)
            }
            token.text.equals("SV_Coverage", ignoreCase = true) -> {
                coverage.add(token)
                if (firstCoverage.size < 2) firstCoverage.add(token)
            }
        }
    }

    fun addRecord(other: Outputs, site: CodeToken) {
        records.getOrPut(other) { mutableListOf() }.add(site)
        for (field in other.firstPositions) if (firstPositions.size < 2) firstPositions.add(field)
        for (field in other.firstCoverage) if (firstCoverage.size < 2) firstCoverage.add(field)
    }

    fun duplicate(semantic: String): CodeToken? =
        if (semantic == "SV_Position") firstPositions.getOrNull(1) else firstCoverage.getOrNull(1)
}

/** Restrict the shape so location, component and dual-source attributes cannot override a slot. */
private fun List<CodeToken>.outputFields(): Outputs? {
    val fields = Outputs()
    for (i in indices step 5) {
        ProgressManager.checkCanceled()
        if (!outputType.matches(word(i)) || !word(i + 1).isAsciiIdentifier() ||
            word(i + 2) != ":" || word(i + 4) != ";"
        ) return null
        fields.add(this[i + 3])
    }
    return fields
}

private fun List<CodeToken>.outputs(records: Map<String, Outputs?>): Outputs? {
    if (!word(1).isAsciiIdentifier() || word(2) != "(") return null
    val outputs = Outputs()
    var i = 3
    while (word(i) != ")") {
        ProgressManager.checkCanceled()
        val direction = word(i)
        if (direction == "out" || direction == "inout" || direction == "in") i++
        val type = word(i++)
        if (!type.isAsciiIdentifier() || !word(i++).isAsciiIdentifier()) return null
        val parameter = this[i - 1]
        val semantic = if (word(i) == ":") {
            i++
            getOrNull(i++) ?: return null
        } else {
            null
        }
        if (direction == "out" || direction == "inout") {
            if (semantic == null) {
                outputs.addRecord(records[type] ?: return null, parameter)
            } else if (outputType.matches(type)) {
                outputs.add(semantic)
            } else {
                return null
            }
        }
        if (word(i) == ")") break
        if (word(i++) != ",") return null
    }
    val result = word(0)
    when {
        i == lastIndex && result != "void" -> outputs.addRecord(records[result] ?: return null, first())
        i == lastIndex -> return outputs
        i + 2 == lastIndex && word(i + 1) == ":" && outputType.matches(result) -> outputs.add(last())
        else -> return null
    }
    return outputs
}
