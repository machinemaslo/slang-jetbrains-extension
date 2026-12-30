package slanglsp.gpu.validation

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.hasSourceName
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.gpu.runtime.firstConflict
import slanglsp.language.directiveAwareTokens
import slanglsp.renderdoc.Binding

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
    val indexed = hashMapOf<PipelineEntry, MutableMap<String, ValidationReport?>>()
    for (report in reports) {
        val target = report.target
        if (report.state != ValidationState.PASSED || !target.file.isValid || report.result?.shaderInterface == null ||
            !target.file.path.startsWith(prefix)
        ) continue
        val key = PipelineEntry(target.file.path.removePrefix(prefix), target.entry)
        val builds = indexed.getOrPut(key) { hashMapOf() }
        val name = report.variant.name
        builds[name] = if (name in builds) null else report
    }
    val diagnostics = mutableListOf<ValidationReport>()
    val declarations = hashMapOf<VirtualFile, ShaderDeclarations>()
    for (link in links) {
        val producers = indexed[link.producer] ?: continue
        val consumers = indexed[link.consumer] ?: continue
        for (variant in (if (consumers.size <= producers.size) consumers else producers).keys) {
            ProgressManager.checkCanceled()
            val writer = producers[variant] ?: continue
            val reader = consumers[variant] ?: continue
            if (reader.variant != writer.variant) continue
            val result = checkNotNull(reader.result)
            val source = checkNotNull(writer.result?.shaderInterface)
            val target = checkNotNull(result.shaderInterface)
            val problems = link.problems(source, target)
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
            diagnostics.add(reader.copy(result = result.copy(diagnostics = issues)))
        }
    }
    return if (diagnostics.isEmpty()) reports else reports + diagnostics
}

internal fun PipelineLink.problems(source: CompiledInterface, target: CompiledInterface): List<String> = buildList {
    if (written != null && read != null) {
        val writer = source.record(written) ?: return@buildList
        val reader = target.record(read) ?: return@buildList
        val difference = writer.difference(reader) ?: return@buildList
        add(message("gpu.pipeline.buffer", name, producer.path, written, read, difference.description()))
        return@buildList
    }
    if (source.stage != "Vertex" || target.stage != "Pixel") return@buildList
    val input = target.inputs.firstConflict(source.outputs)
    if (input != null) {
        val output = source.outputs[input.slot]
        add(message(
            "gpu.pipeline.stage", name, input.slot.toString(), shaderType(input.type, input.components), producer.path,
            output?.let { shaderType(it.type, it.components) } ?: message("gpu.stage.interface.absent"),
        ))
    }
    val vertex = source.descriptors
    val fragment = target.descriptors
    for (address in (if (vertex.size < fragment.size) vertex else fragment).keys) {
        val provided = vertex[address]?.descriptorType() ?: continue
        val required = fragment[address]?.descriptorType() ?: continue
        if (provided != required) add(message(
            "gpu.pipeline.binding", name, address.set.toString(), address.binding.toString(),
            producer.path, provided, required,
        ))
    }
}

private fun Binding.descriptorType(): String? = when {
    kind == "constant" -> "VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER"
    kind == "sampler" -> "VK_DESCRIPTOR_TYPE_SAMPLER"
    resourceKind == "Buffer" -> "VK_DESCRIPTOR_TYPE_STORAGE_BUFFER"
    resourceKind == "Texture" && kind == "read" -> "VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE"
    resourceKind == "Texture" && kind == "storage" -> "VK_DESCRIPTOR_TYPE_STORAGE_IMAGE"
    else -> null
}
