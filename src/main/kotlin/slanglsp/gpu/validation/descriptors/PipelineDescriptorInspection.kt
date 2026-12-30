package slanglsp.gpu.validation.descriptors

import com.intellij.codeInspection.ProblemsHolder
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.validation.PipelineInspection
import slanglsp.gpu.validation.currentText
import slanglsp.gpu.validation.reportAt

internal class PipelineDescriptorInspection : PipelineInspection() {
    override fun getShortName() = "SlangPipelineDescriptor"
    override fun getStaticDescription() = message("gpu.pipeline.descriptor.description")

    override fun inspect(holder: ProblemsHolder, snapshot: RuntimeSnapshot) {
        val path = holder.file.virtualFile?.path ?: return
        if (path !in snapshot.files) return
        val reported = hashSetOf<Int>()
        for ((capture, fragment) in snapshot.fragments) {
            val conflicts = fragment.descriptorConflicts[path] ?: continue
            if (!holder.file.currentText().contentEquals(fragment.reviewSources[path])) continue
            for ((offset, conflict) in conflicts) {
                if (!reported.add(offset)) continue
                val texture = conflict.texture
                val buffer = conflict.buffer
                val here = if (texture.path == path && texture.fact.offset == offset) texture else buffer
                holder.reportAt(offset, here.fact.name, message(
                    "gpu.pipeline.descriptor.problem", capture.substringAfterLast('/').substringAfterLast('\\'),
                    conflict.event.toString(), conflict.pipeline, conflict.address.set.toString(),
                    conflict.address.binding.toString(), texture.fact.stage, texture.fact.name,
                    buffer.fact.stage, buffer.fact.name,
                ))
            }
        }
    }
}
