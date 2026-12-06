package slanglsp.editor.navigation

import com.intellij.ide.hierarchy.HierarchyBrowser
import com.intellij.ide.hierarchy.HierarchyNodeDescriptor
import com.intellij.ide.hierarchy.HierarchyProvider
import com.intellij.ide.hierarchy.HierarchyTreeStructure
import com.intellij.ide.hierarchy.TypeHierarchyBrowserBase
import com.intellij.ide.hierarchy.ViewSubtypesHierarchyAction
import com.intellij.ide.hierarchy.ViewSupertypesHierarchyAction
import com.intellij.ide.util.treeView.NodeDescriptor
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ui.util.CompositeAppearance
import com.intellij.psi.PsiElement
import com.intellij.ui.tree.LeafState
import javax.swing.JPanel
import javax.swing.JTree
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken

private val TYPE_DECLARATION_KEYWORDS = setOf("interface", "struct", "class", "enum")

/** Availability is a local token check; the platform expands hierarchy nodes in the background. */
internal class TypeHierarchy : HierarchyProvider {
    override fun getTarget(dataContext: DataContext): PsiElement? {
        val file = CommonDataKeys.PSI_FILE.getData(dataContext)?.takeIf { it.fileType === SlangFileType } ?: return null
        val offset = CommonDataKeys.EDITOR.getData(dataContext)?.caretModel?.offset ?: return null
        val leaf = file.findElementAt(offset) ?: return null
        return leaf.takeIf {
            it.node.elementType === SlangLexer.TYPE || it.adjacentCodeToken(false)?.text in TYPE_DECLARATION_KEYWORDS
        }
    }

    override fun createHierarchyBrowser(target: PsiElement): HierarchyBrowser = Browser(target.project, target)

    override fun browserActivated(hierarchyBrowser: HierarchyBrowser) {
        val browser = hierarchyBrowser as Browser
        val view = if (browser.isInterface) TypeHierarchyBrowserBase.getSubtypesHierarchyType()
        else TypeHierarchyBrowserBase.getSupertypesHierarchyType()
        browser.changeView(view)
    }

    private class Browser(project: Project, element: PsiElement) : TypeHierarchyBrowserBase(project, element) {
        override fun prependActions(actionGroup: DefaultActionGroup) {
            actionGroup.add(ViewSupertypesHierarchyAction())
            actionGroup.add(ViewSubtypesHierarchyAction())
        }

        override fun createTrees(trees: MutableMap<in String, in JTree>) {
            trees[getSubtypesHierarchyType()] = createTree(true)
            trees[getSupertypesHierarchyType()] = createTree(true)
        }

        override fun createHierarchyTreeStructure(type: String, psiElement: PsiElement): HierarchyTreeStructure {
            val direction = if (type == getSubtypesHierarchyType()) {
                ConformanceNavigation.Direction.SUBTYPES
            } else {
                ConformanceNavigation.Direction.SUPERTYPES
            }
            val scope = currentScopeType ?: SCOPE_ALL
            return object : HierarchyTreeStructure(myProject, Node(psiElement, null)) {
                override fun getLeafState(element: Any): LeafState =
                    (element as? Node)?.leafState ?: super.getLeafState(element)

                override fun buildChildren(descriptor: HierarchyNodeDescriptor): Array<Any> {
                    val parent = descriptor.psiElement ?: return emptyArray()
                    val ancestors = generateSequence(descriptor) { it.parentDescriptor as? HierarchyNodeDescriptor }
                        .mapNotNull(HierarchyNodeDescriptor::getPsiElement).toHashSet()
                    val targets = ConformanceNavigation.hierarchyTargets(parent, getSearchScope(scope, psiElement), direction, ancestors)
                    return targets.map { target ->
                        // Use the graph's scoped leaf state so painting an expander does not load the branch.
                        val state = if (target.hasChildren) LeafState.NEVER else LeafState.ALWAYS
                        Node(target.element, descriptor, state)
                    }.toTypedArray()
                }
            }
        }

        override fun getElementFromDescriptor(descriptor: HierarchyNodeDescriptor): PsiElement? = descriptor.psiElement
        override fun getComparator(): Comparator<NodeDescriptor<*>> = compareBy { it.toString() }
        override fun isInterface(psiElement: PsiElement): Boolean =
            psiElement.containingFile?.findElementAt(psiElement.textOffset)?.adjacentCodeToken(false)?.textMatches("interface") == true
        override fun isApplicableElement(element: PsiElement): Boolean = element.containingFile?.fileType === SlangFileType
        override fun canBeDeleted(psiElement: PsiElement?): Boolean = false
        override fun getQualifiedName(psiElement: PsiElement?): String? = psiElement?.text
        override fun createLegendPanel(): JPanel? = null
    }

    private class Node(
        element: PsiElement,
        parent: HierarchyNodeDescriptor?,
        val leafState: LeafState = LeafState.ASYNC,
    ) : HierarchyNodeDescriptor(element.project, parent, element, parent == null) {
        override fun update(): Boolean {
            val changed = super.update()
            val element = psiElement ?: return invalidElement()
            val previous = myHighlightedText
            myHighlightedText = CompositeAppearance().also {
                it.ending.addText(element.text)
                it.ending.addText(" (${element.containingFile.name})", getPackageNameAttributes())
            }
            myName = myHighlightedText.text
            return changed || previous != myHighlightedText
        }
    }
}
