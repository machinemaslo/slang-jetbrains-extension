package slanglsp.editor.rendergraph

import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/** Do not decode a record, array or matrix until its parent is expanded. */
internal class InspectorNode(
    label: String,
    val activate: (() -> Unit)? = null,
    private var populate: (() -> List<InspectorNode>)? = null,
) : DefaultMutableTreeNode(label) {
    override fun isLeaf() = populate == null && super.getChildCount() == 0

    override fun getChildCount(): Int {
        val build = populate
        if (build != null) {
            populate = null
            build().forEach(::add)
        }
        return super.getChildCount()
    }
}

internal class InspectorTree(title: String) : Tree() {
    init {
        isRootVisible = false
        showsRootHandles = true
        getAccessibleContext().accessibleName = title
        font = graphCodeFont(JBFont.regular().size2D)
        TreeSpeedSearch.installOn(this)
        registerKeyboardAction({
            val node = lastSelectedPathComponent as? InspectorNode ?: return@registerKeyboardAction
            val path = selectionPath ?: return@registerKeyboardAction
            when {
                node.activate != null -> node.activate.invoke()
                isExpanded(path) -> collapsePath(path)
                else -> expandPath(path)
            }
        }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val node = getPathForLocation(e.x, e.y)?.lastPathComponent as? InspectorNode
                node?.activate?.invoke()
            }
        })
    }

    fun replace(nodes: List<InspectorNode>) {
        val root = DefaultMutableTreeNode()
        nodes.forEach(root::add)
        model = DefaultTreeModel(root)
    }
}

/** Reflection emits paths such as lights[2].position. Preserve their original order. */
internal fun variableNodes(names: List<String>, field: (Int, String) -> InspectorNode): List<InspectorNode> {
    val paths = names.map { name -> name.replace("[", ".[").split('.').filter(String::isNotEmpty).take(32) }
    fun level(indices: List<Int>, depth: Int): List<InspectorNode> =
        indices.groupBy { paths[it].getOrNull(depth) }.flatMap { (name, members) ->
            if (name == null || members.any { paths[it].size <= depth + 1 }) {
                members.map { field(it, name ?: names[it]) }
            } else {
                listOf(InspectorNode(name) { level(members, depth + 1) })
            }
        }
    return level(names.indices.toList(), 0)
}
