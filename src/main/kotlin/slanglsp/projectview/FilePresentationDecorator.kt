package slanglsp.projectview

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ProjectViewNodeDecorator
import com.intellij.psi.PsiFile
import com.intellij.ui.SimpleTextAttributes
import slanglsp.SlangBundle
import slanglsp.build.discoveredTargets
import slanglsp.language.SlangFileType
import slanglsp.language.filePresentation

/** Labels the file's source role and declared shader stages in the Project tool window. */
// Inherit the platform's unused, deprecated default overload without emitting a Kotlin bridge.
@JvmDefaultWithoutCompatibility
class FilePresentationDecorator : ProjectViewNodeDecorator {
    override fun decorate(node: ProjectViewNode<*>, data: PresentationData) {
        val file = node.value as? PsiFile ?: return
        if (!file.isValid || file.fileType !== SlangFileType) {
            return
        }

        val source = filePresentation(file)
        val extra = discoveredTargets(file)
        val stages = if (extra.isEmpty()) source.stages else (source.stages + extra.map { it.stage }).distinct()
        if (data.tooltip == null) {
            data.tooltip = when {
                SlangFileType.isHeader(file.virtualFile) -> SlangBundle.message("project.view.header")
                source.module?.primary == true -> SlangBundle.message("project.view.primary.module")
                source.module != null -> SlangBundle.message("project.view.module.implementation")
                stages.isNotEmpty() -> SlangBundle.message("project.view.shader.entry.points")
                else -> null
            }
        }
        if (stages.isEmpty()) {
            return
        }

        if (data.coloredText.isEmpty()) {
            data.addText(data.presentableText ?: file.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        }
        val suffix = stages.joinToString(", ", prefix = " [", postfix = "]")
        data.addText(suffix, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
    }
}
