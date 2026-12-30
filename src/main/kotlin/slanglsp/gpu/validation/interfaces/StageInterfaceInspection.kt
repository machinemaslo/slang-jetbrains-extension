package slanglsp.gpu.validation.interfaces

import com.intellij.codeInspection.ProblemsHolder
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.validation.PipelineInspection
import slanglsp.gpu.validation.currentText
import slanglsp.gpu.validation.reportAt
import slanglsp.gpu.validation.shaderType

internal class StageInterfaceInspection : PipelineInspection() {
    override fun getShortName() = "SlangStageInterface"

    override fun getStaticDescription() = message("gpu.stage.interface.description")

    override fun inspect(holder: ProblemsHolder, snapshot: RuntimeSnapshot) {
        val file = holder.file
        val path = file.virtualFile?.path ?: return
        val reported = hashSetOf<Int>()
        snapshot.stageConflicts(path, file.currentText()) { offset, capture, vertex, fragment, conflict ->
            if (!reported.add(offset)) return@stageConflicts
            val text = message(
                "gpu.stage.interface.problem",
                capture.substringAfterLast('/').substringAfterLast('\\'), conflict.event.toString(),
                conflict.input.slot.toString(), fragment, shaderType(conflict.input.type, conflict.input.components), vertex,
                conflict.output?.let { shaderType(it.type, it.components) } ?: message("gpu.stage.interface.absent"),
            )
            holder.reportAt(offset, fragment, text)
        }
    }
}

