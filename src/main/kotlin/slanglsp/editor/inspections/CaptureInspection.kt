package slanglsp.editor.inspections

import slanglsp.gpu.connections.query.ResourceLinks
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.components.service
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.FindingKind

internal abstract class CaptureInspection(private val kind: FindingKind) : LocalInspectionTool() {
    override fun getShortName() = "SlangGpu" + kind.name.lowercase().replaceFirstChar { it.uppercase() }

    override fun getStaticDescription() = message("gpu.inspection.description", displayName)

    override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor>? {
        val rows = file.project.service<ResourceLinks>().observations(file.virtualFile?.path)?.findings ?: return null
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        for ((offset, observations) in rows) {
            val first = observations.examples().firstOrNull { it.kind == kind } ?: continue
            val element = file.findElementAt(offset)?.takeIf { it.textOffset == offset } ?: continue
            val capture = first.capture.substringAfterLast('/').substringAfterLast('\\')
            val text = message("gpu.inspection.at", displayName, capture, first.event.toString(), first.resource)
            holder.registerProblem(element, text, ProblemHighlightType.GENERIC_ERROR_OR_WARNING)
        }
        return holder.resultsArray
    }
}

internal class AttachmentInspection : CaptureInspection(FindingKind.ATTACHMENT)
internal class DescriptorInspection : CaptureInspection(FindingKind.DESCRIPTOR)
internal class UnboundInspection : CaptureInspection(FindingKind.UNBOUND)
internal class OverwriteInspection : CaptureInspection(FindingKind.OVERWRITE)
internal class UnconsumedInspection : CaptureInspection(FindingKind.UNCONSUMED)
internal class LayoutInspection : CaptureInspection(FindingKind.LAYOUT)
