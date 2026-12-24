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

internal fun BufferRecords.nodes(type: String, jump: (String) -> (() -> Unit)?): List<InspectorNode> {
    val fields = layout.fields
    val names = fields.map { it.name }
    return List(count) { record ->
        InspectorNode("[${first + record}] $type") {
            variableNodes(names) { i, name ->
                val f = fields[i]
                val navigate = jump(f.name)
                fun row(start: Int, count: Int) = components(record, i, start, count)
                fun element(index: Int, label: String): InspectorNode {
                    val size = f.rows * f.columns
                    val base = index * size
                    if (f.rows == 1 || f.columns == 1) return InspectorNode("$label = ${row(base, size)}", navigate)
                    return InspectorNode("$label · ${f.rows}×${f.columns}") {
                        List(f.rows) { r ->
                            InspectorNode("[$r]  ${row(base + r * f.columns, f.columns)}", navigate)
                        }
                    }
                }
                val label = "$name · ${f.scalar} +${f.offset}"
                if (f.elements == 1) element(0, label) else InspectorNode("$label [${f.elements}]") {
                    List(f.elements) { element(it, "[$it]") }
                }
            }
        }
    }
}
