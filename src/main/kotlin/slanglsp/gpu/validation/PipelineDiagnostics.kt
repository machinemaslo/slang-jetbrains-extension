package slanglsp.gpu.validation

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.hasSourceName
import slanglsp.build.CompilationEvidence
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.language.directiveAwareTokens

private class EndpointBuild(val report: ValidationReport, val result: ShaderResult, val evidence: CompilationEvidence)

/** Join only successful, current builds. Derived warnings never enter the compiler result cache. */
internal fun pipelineDiagnostics(project: Project, reports: List<ValidationReport>): List<ValidationReport> {
    if (project.isDisposed || !ProjectTrust.isTrusted(project)) return emptyList()
    val file = pipelineFile(project) ?: return reports
    if (file.`is`(VFileProperty.SYMLINK) || file.length > 65536 || file.isDirectory) return reports
    val documents = FileDocumentManager.getInstance()
    val document = documents.getDocument(file)?.takeIf { it.textLength <= 65536 } ?: return reports
    val links = pipelineLinks(document.text)
    if (links.isEmpty()) return reports
    val prefix = "${file.parent.path}/"
    val compiler = project.getServiceIfCreated(ShaderCompiler::class.java) ?: return reports
    val indexed = hashMapOf<PipelineEntry, MutableMap<String, EndpointBuild?>>()
    for (link in links) {
        indexed.getOrPut(link.producer) { hashMapOf() }
        indexed.getOrPut(link.consumer) { hashMapOf() }
    }
    for (report in reports) {
        ProgressManager.checkCanceled()
        val target = report.target
        if (report.state != ValidationState.PASSED || !target.file.isValid || !target.file.path.startsWith(prefix)) continue
        val result = report.result ?: continue
        val key = PipelineEntry(target.file.path.removePrefix(prefix), target.entry)
        val builds = indexed[key] ?: continue
        val name = report.variant.name
        builds[name] = if (name in builds) null else compiler.currentEvidence(target, report.variant, result)?.let {
            EndpointBuild(report, result, it)
        }
    }
    val diagnostics = mutableListOf<ValidationReport>()
    val declarations = hashMapOf<VirtualFile, ShaderDeclarations>()
    for (link in links) {
        val producers = indexed.getValue(link.producer)
        val consumers = indexed.getValue(link.consumer)
        for (variant in (if (consumers.size <= producers.size) consumers else producers).keys) {
            ProgressManager.checkCanceled()
            val writer = producers[variant] ?: continue
            val endpoint = consumers[variant] ?: continue
            val reader = endpoint.report
            if (reader.variant != writer.report.variant || !writer.evidence.compatibleWith(endpoint.evidence)) continue
            val problems = link.problems(writer.evidence.artifact, endpoint.evidence.artifact)
            if (problems.isEmpty()) continue
            val shader = reader.target
            val text = documents.getDocument(shader.file) ?: continue
            val contents = text.immutableCharSequence
            if (!contents.hasSourceName(shader.offset, shader.entry)) continue
            val offset = link.read?.let { name ->
                declarations.getOrPut(shader.file) {
                    ShaderDeclarations(directiveAwareTokens(contents).toList())
                }.unique(name)?.offset
            } ?: shader.offset
            val line = text.getLineNumber(offset)
            val column = offset - text.getLineStartOffset(line) + 1
            val issues = problems.map { ShaderDiagnostic(shader.file, line + 1, column, it, false) }
            diagnostics.add(reader.copy(result = endpoint.result.copy(diagnostics = issues)))
        }
    }
    return if (diagnostics.isEmpty()) reports else reports + diagnostics
}
