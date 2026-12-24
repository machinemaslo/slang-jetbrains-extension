package slanglsp.editor.rendergraph

import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.HierarchyEvent
import java.io.IOException
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.tree.TreePath
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.DescriptorGroup
import slanglsp.gpu.graph.FrameEdge
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.ResourceAccess

private const val PAGE_SIZE = 64

/** One row per observed element, never one row per possible index in a bindless array. */
internal class DescriptorPanel(
    groups: Collection<DescriptorGroup>,
    private val labels: GraphLabels,
    unbound: List<ResourceAccess>,
    selected: Int?,
    private val session: InspectionSession?,
    private val inspections: Inspections,
    private val source: (FrameEdge) -> (() -> Unit)?,
    private val open: (FrameEdge) -> Unit,
) : JPanel(BorderLayout()) {
    private inner class Row(
        val group: String, val slot: Int, val link: FrameEdge?, val accessed: Boolean, val cells: List<String>,
    ) {
        val shaderType by lazy { link?.let(labels.code::port)?.type?.text }
    }

    private val rows = groups.flatMap { group ->
        group.slots.flatMap { slot ->
            val links = group.bySlot[slot.slot].orEmpty().distinctBy { it.access }
            val missing = unbound.filter {
                (slot.category == "set" || it.groupIndex >= 0) && it.group == group.space && it.port == slot.slot.toLong()
            }
            fun row(link: FrameEdge?, access: ResourceAccess?): Row {
                val address = slot.address.ifEmpty { slot.slot.toString() }
                val binding = if (access == null || slot.kind.startsWith("INLINE_UNIFORM_BLOCK") ||
                    slot.count == 1 && access.element == 0L
                ) address else "$address[${access.element}]"
                val status = when {
                    access?.evidence == "Unbound" -> message("graph.unbound")
                    link != null -> "${message("graph.accessed")} · ${access?.mode}"
                    else -> slot.stateLabel()
                }
                val cells = listOf(binding, link?.let(labels::port).orEmpty(), status, slot.typeLabel(),
                    link?.access?.resource.orEmpty())
                val accessed = link != null || access == null && slot.status == "accessed"
                return Row(group.label(), slot.slot, link, accessed, cells)
            }
            if (links.isEmpty() && missing.isEmpty()) listOf(row(null, null))
            else links.map { row(it, it.access) } + missing.map { row(null, it) }
        }
    }
    private val search = SearchTextField(false)
    private val accessed = inspectorCheckBox(message("graph.accessedOnly"))
    val tree = InspectorTree(message("graph.bindings"))
    private val requests = mutableMapOf<InspectorNode, ImageRequest>()
    private val preview = Thumbnail().apply {
        preferredSize = JBUI.size(120, 88)
        isVisible = false
    }
    private var loading: Job? = null
    private var current: ImageRequest? = null
    private val range = JBLabel().apply { font = inspectorFont }
    private var page = 0
    private val previous = inspectorLink(message("graph.previous")) { display(page - 1) }
    private val next = inspectorLink(message("graph.next")) { display(page + 1) }

    init {
        search.textEditor.emptyText.text = message("graph.searchBindings")
        search.textEditor.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = display(0)
        })
        accessed.addActionListener { display(0) }
        add(JPanel(BorderLayout()).apply {
            add(search, BorderLayout.NORTH)
            add(JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(8), JBUI.scale(3))).apply {
                add(accessed)
                add(previous)
                add(range)
                add(next)
            }, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(inspectorScroll(tree).apply {
            viewport.addChangeListener { refreshPreview() }
        }, BorderLayout.CENTER)
        add(preview, BorderLayout.SOUTH)
        tree.addTreeSelectionListener { refreshPreview() }
        tree.addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) refreshPreview()
        }
        val index = rows.indexOfFirst { it.slot == selected }
        display(index.coerceAtLeast(0) / PAGE_SIZE, selected)
    }

    private fun refreshPreview() {
        val source = session ?: return
        val path = tree.selectionPath
        val request = if (tree.isShowing && path != null &&
            tree.getPathBounds(path)?.intersects(tree.visibleRect) == true
        ) requests[path.lastPathComponent] else null
        if (request == current) return
        current = request
        loading?.cancel()
        preview.preview = null
        preview.isVisible = false
        if (request == null) return
        preview.accessibleContext.accessibleName = request.resource
        loading = source.scope.launch {
            val result = try {
                source.previews(listOf(request))[request]
            } catch (_: IOException) {
                return@launch
            }
            ensureActive()
            preview.preview = result
            preview.isVisible = result?.image != null
            if (preview.isVisible) tree.scrollPathToVisible(path)
        }
    }

    private fun display(number: Int, selected: Int? = null) {
        val query = search.text.trim()
        val matches = rows.filter { row ->
            (!accessed.isSelected || row.accessed) &&
                (row.group.contains(query, true) || row.cells.any { it.contains(query, ignoreCase = true) } ||
                    row.shaderType?.contains(query, ignoreCase = true) == true)
        }
        page = number.coerceIn(0, (matches.size - 1).coerceAtLeast(0) / PAGE_SIZE)
        val start = page * PAGE_SIZE
        val visible = matches.subList(start, minOf(start + PAGE_SIZE, matches.size))
        previous.isEnabled = start > 0
        next.isEnabled = start + visible.size < matches.size
        range.text = if (matches.isEmpty()) "0" else "${start + 1}–${start + visible.size} / ${matches.size}"
        var target: InspectorNode? = null
        requests.clear()
        val roots = visible.groupBy { it.group }.map { (group, entries) ->
            InspectorNode(group).apply {
                for (entry in entries) {
                    val (address, name, status, type, id) = entry.cells
                    val caption = listOf(address, name, status).filter(String::isNotBlank).joinToString(" · ")
                    val node = InspectorNode(caption, entry.link?.let { { open(it) } })
                    entry.shaderType?.let { node.add(InspectorNode(it)) }
                    node.add(InspectorNode(type))
                    entry.link?.let { link ->
                        val resource = InspectorNode("${message("graph.resource")} · $id", { open(link) })
                        node.add(resource)
                        inspections.edges[link]?.takeIf { it.issue == null }?.let {
                            requests[node] = it.request
                            requests[resource] = it.request
                        }
                        source(link)?.let { node.add(InspectorNode(message("graph.open"), it)) }
                    }
                    add(node)
                    if (entry.slot == selected && target == null) target = node
                }
            }
        }
        tree.replace(roots)
        roots.forEach { tree.expandPath(TreePath(it.path)) }
        target?.let {
            val path = TreePath(it.path)
            tree.expandPath(path)
            tree.selectionPath = path
            tree.scrollPathToVisible(path)
        }
    }
}
