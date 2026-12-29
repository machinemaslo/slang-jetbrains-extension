package slanglsp.editor.navigation.gpu

import javax.swing.tree.DefaultMutableTreeNode
import slanglsp.SlangBundle.message
import slanglsp.renderdoc.BufferField

/** Only the selected record is decoded. Neighbor records share its byte page. */
internal class RecordTree(
    private val values: BufferRecords, private val selected: Int,
    private val changedOnly: Boolean,
) {
    private val first = selected / HISTORY_PAGE * HISTORY_PAGE
    private val branches = hashMapOf<String, DefaultMutableTreeNode>()
    private val active = DefaultMutableTreeNode("[${values.first + selected}]")
    val root = DefaultMutableTreeNode()
    val row = selected - first

    init {
        for (index in first until minOf(values.count, first + HISTORY_PAGE)) {
            root.add(if (index == selected) active else DefaultMutableTreeNode("[${values.first + index}]"))
        }
    }

    fun record(index: Int) = values.first + first + index

    fun add(index: Int, field: BufferField, value: String) {
        if (changedOnly && !values.changed(selected, index)) return
        val parts = field.name.split('.', limit = 32)
        var parent = active
        var end = -1
        for (part in parts.dropLast(1)) {
            end += part.length + 1
            val key = field.name.substring(0, end)
            parent = branches.getOrPut(key) { DefaultMutableTreeNode(part).also(parent::add) }
        }
        val name = parts.last()
        if (field.elements == 1 && field.rows == 1) {
            parent.add(DefaultMutableTreeNode("$name  =  $value"))
            return
        }
        val branch = DefaultMutableTreeNode(name)
        parent.add(branch)
        for (element in 0 until field.elements) {
            val matrix = if (field.elements > 1 && field.rows > 1) {
                DefaultMutableTreeNode("[$element]").also(branch::add)
            } else branch
            for (row in 0 until field.rows) {
                val label = if (field.rows > 1) row else element
                val text = values.field(selected, index, row = element * field.rows + row)
                matrix.add(DefaultMutableTreeNode("[$label]  =  $text"))
            }
        }
    }

    fun finish(): DefaultMutableTreeNode {
        if (active.childCount == 0) active.add(DefaultMutableTreeNode(message("vision.noChanges")))
        return root
    }
}
