package slanglsp.projectview

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.TreeStructureProvider
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import slanglsp.build.ShaderTargets
import slanglsp.language.NodeIcons
import slanglsp.language.ShaderEntryPoint
import slanglsp.language.SlangFileType

/** Keep the IDE's file node, including any children supplied by file nesting providers. */
class EntryPointTreeProvider : TreeStructureProvider, DumbAware {
    override fun modify(
        parent: AbstractTreeNode<*>,
        children: Collection<AbstractTreeNode<*>>,
        settings: ViewSettings?,
    ): Collection<AbstractTreeNode<*>> {
        if (settings?.isShowMembers != true) return children
        val file = (parent as? PsiFileNode)?.value ?: return children
        if (!file.isValid || file.fileType !== SlangFileType || file.virtualFile == null) return children
        val entries = ShaderTargets.entries(file)
        if (entries.isEmpty()) return children
        return children + entries.map { EntryPointNode(file, it, settings) }
    }
}

internal val ShaderEntryPoint.label: String
    get() = stages.joinToString(", ", prefix = "$name [", postfix = "]")

private data class EntryPointKey(val file: VirtualFile, val entry: ShaderEntryPoint)

private class EntryPointNode(file: PsiFile, entry: ShaderEntryPoint, settings: ViewSettings?) :
    ProjectViewNode<EntryPointKey>(file.project, EntryPointKey(file.virtualFile, entry), settings) {
    private val target = DeclarationTarget(file, entry.offset, entry.name)

    override fun update(presentation: PresentationData) {
        presentation.presentableText = value.entry.label
        presentation.setIcon(NodeIcons.stage(value.entry.stages))
    }

    override fun isAlwaysLeaf(): Boolean = true

    override fun getChildren(): Collection<AbstractTreeNode<*>> = emptyList()

    override fun contains(file: VirtualFile): Boolean = file == value.file

    override fun canNavigate(): Boolean = target.canNavigate()

    override fun canNavigateToSource(): Boolean = canNavigate()

    override fun navigate(requestFocus: Boolean) = target.navigate(requestFocus)
}
