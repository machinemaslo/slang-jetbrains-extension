package slanglsp.gpu.validation

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.hasSourceName
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState

/** Compare only the selected stages in the active variant. Derived warnings never enter the compiler cache. */
internal fun StageSelection.pipelineDiagnostics(
    project: Project,
    reports: List<ValidationReport>,
    active: ShaderVariant,
    onStages: (ValidationReport, ValidationReport) -> Unit,
): List<ValidationReport> {
    if (project.isDisposed || !ProjectTrust.isTrusted(project)) return emptyList()
    if (vertex?.file?.isValid != true || fragment?.file?.isValid != true) return reports
    val compiler = project.getServiceIfCreated(ShaderCompiler::class.java) ?: return reports
    val stages = reports.filter {
        ProgressManager.checkCanceled()
        it.state == ValidationState.PASSED && it.variant == active && contains(it.target)
    }
    val producer = stages.singleOrNull { it.target.stage == "vertex" } ?: return reports
    val consumer = stages.singleOrNull { it.target.stage == "fragment" } ?: return reports
    val output = compiler.currentEvidence(producer.target, active, producer.result ?: return reports) ?: return reports
    val result = consumer.result ?: return reports
    val shader = consumer.target
    val input = compiler.currentEvidence(shader, active, result) ?: return reports
    if (!output.compatibleWith(input)) return reports
    onStages(producer, consumer)
    fun ShaderTarget.endpoint() = PipelineEntry(file.path.removePrefix("${project.basePath}/"), entry)
    val link = PipelineLink("${vertex.entry} → ${fragment.entry}", vertex.endpoint(), fragment.endpoint())
    val problems = link.problems(output.artifact, input.artifact)
    if (problems.isEmpty()) return reports
    val text = FileDocumentManager.getInstance().getDocument(shader.file) ?: return reports
    if (!text.immutableCharSequence.hasSourceName(shader.offset, shader.entry)) return reports
    val line = text.getLineNumber(shader.offset)
    val column = shader.offset - text.getLineStartOffset(line) + 1
    val issues = problems.map { ShaderDiagnostic(shader.file, line + 1, column, it, false) }
    return reports + consumer.copy(result = result.copy(diagnostics = issues))
}
