package slanglsp.projectview

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiFile

class SourceStructureViewFactory : PsiStructureViewFactory, DumbAware {
    override fun getStructureViewBuilder(psiFile: PsiFile): TreeBasedStructureViewBuilder =
        object : TreeBasedStructureViewBuilder() {
            override fun isRootNodeShown(): Boolean = false

            override fun createStructureViewModel(editor: Editor?): StructureViewModel =
                SourceModel(psiFile, editor).withSorters(Sorter.ALPHA_SORTER)
        }
}

private class SourceModel(file: PsiFile, editor: Editor?) :
    StructureViewModelBase(file, editor, FileElement(file)), StructureViewModel.ElementInfoProvider {
    override fun isAlwaysShowsPlus(element: StructureViewTreeElement): Boolean = false

    override fun isAlwaysLeaf(element: StructureViewTreeElement): Boolean =
        (element.value as? OutlineItem)?.children?.isEmpty() == true

    // Slang PSI consists of sibling tokens: find the innermost declaration by its full source range.
    override fun getCurrentEditorElement(): Any? {
        val offset = editor?.caretModel?.offset ?: return null
        val file = psiFile?.takeIf { it.isValid } ?: return null
        var items = sourceOutline(file)
        var selected: OutlineItem? = null
        while (items.isNotEmpty()) {
            val index = items.binarySearch {
                when {
                    offset < it.range.startOffset -> 1
                    offset >= it.range.endOffset -> -1
                    else -> 0
                }
            }
            if (index < 0) break
            selected = items[index]
            items = selected.children
        }
        return selected
    }
}

private abstract class NavigableElement(private val target: Navigatable) : StructureViewTreeElement {
    override fun navigate(requestFocus: Boolean) = target.navigate(requestFocus)

    override fun canNavigate(): Boolean = target.canNavigate()

    override fun canNavigateToSource(): Boolean = target.canNavigateToSource()
}

private class FileElement(private val file: PsiFile) : NavigableElement(file) {
    override fun getValue(): PsiFile = file

    override fun getPresentation(): ItemPresentation = file.presentation ?: PresentationData()

    override fun getChildren(): Array<TreeElement> {
        if (!file.isValid) return TreeElement.EMPTY_ARRAY
        val items = sourceOutline(file)
        return Array(items.size) { DeclarationElement(file, items[it]) }
    }
}

private class DeclarationElement(
    file: PsiFile,
    private val item: OutlineItem,
) : NavigableElement(DeclarationTarget(file, item.name.start, item.name.text)) {
    private val children = item.children.map { DeclarationElement(file, it) }

    override fun getValue(): Any = item

    override fun getPresentation(): ItemPresentation = PresentationData(item.label, item.detail, item.icon, null)

    override fun getChildren(): Array<TreeElement> = children.toTypedArray()
}
