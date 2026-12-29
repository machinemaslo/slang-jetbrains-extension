package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.renderdoc.RenderDocOperation
import slanglsp.renderdoc.TexturePreviews

internal fun inspectBindings(editor: Editor, choices: List<CaptureChoice>, overview: Boolean = false) {
    bindingPopup(editor, choices, overview)?.showInBestPositionFor(editor)
}

internal abstract class InspectionPanel(val project: Project) : JPanel(BorderLayout(0, JBUI.scale(4))) {
    val toolbar = JPanel(WrapLayout(FlowLayout.LEADING))
    val status = JBLabel()
    val tree = Tree(DefaultTreeModel(DefaultMutableTreeNode())).apply {
        isRootVisible = false
        showsRootHandles = true
    }
    val scroll = JBScrollPane(tree)
    lateinit var popup: JBPopup
    val request by lazy { InspectionRequest(project, popup) }
    abstract fun select(choice: CaptureChoice)

    init {
        TreeSpeedSearch.installOn(tree)
        add(toolbar, BorderLayout.NORTH)
        add(scroll)
        add(status, BorderLayout.SOUTH)
    }
}

internal fun bindingPopup(editor: Editor, choices: List<CaptureChoice>, overview: Boolean = false): JBPopup? {
    val project = editor.project ?: return null
    if (editor.isDisposed || project.isDisposed || !ProjectTrust.isTrusted(project)) return null
    val available = (choices as? IndexedChoices) ?: choices.filter { it.current(project) }
    if (available.isEmpty()) return null
    val position = if (available is IndexedChoices) available.selected(project).coerceAtLeast(0)
    else available.indexOf(available.inContext(project).first()).coerceAtLeast(0)
    val preferred = available[position]
    if (!preferred.current(project)) return null
    val browser = overview || preferred.access == null
    val content = if (browser) BindingBrowser(project, editor) else ResourcePanel(project)
    val title = if (browser) message("vision.inspect") else preferred.resourceLabel()
    content.tree.accessibleContext.accessibleName = title
    val panel = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(6, 10, 10, 10)
        preferredSize = if (browser) JBUI.size(560, 390) else JBUI.size(490, 345)
        add(content)
    }
    if (available.size > 1) {
        val paths = if (available is IndexedChoices) available.snapshot.fragments.keys else available.mapTo(hashSetOf()) { it.site.path }
        val names = paths.groupingBy { it.substringAfterLast('/') }.eachCount()
        var start = position / HISTORY_PAGE * HISTORY_PAGE
        fun page() = available.subList(start, minOf(available.size, start + HISTORY_PAGE)).toTypedArray()
        val events = ComboBox(page())
        events.accessibleContext.accessibleName = message("vision.select")
        events.renderer = textListCellRenderer { choice: CaptureChoice? ->
            if (choice == null) return@textListCellRenderer ""
            val path = choice.site.path
            val name = path.substringAfterLast('/')
            val capture = if (names[name] == 1) name else path
            val resource = if (browser) "" else "${choice.resourceLabel()} · "
            "$resource${choice.label(false)} · $capture"
        }
        events.selectedIndex = position - start
        fun update() = content.select(events.selectedItem as CaptureChoice)
        events.addActionListener { update() }
        val header = JPanel(BorderLayout()).apply { add(events) }
        if (available.size > HISTORY_PAGE) {
            val previous = JButton(message("vision.previous"))
            val next = JButton(message("vision.next"))
            fun buttons() {
                previous.isEnabled = start > 0
                next.isEnabled = start + HISTORY_PAGE < available.size
            }
            fun move(delta: Int) {
                start += delta
                events.model = DefaultComboBoxModel(page())
                buttons()
                update()
            }
            previous.addActionListener { move(-HISTORY_PAGE) }
            next.addActionListener { move(HISTORY_PAGE) }
            buttons()
            header.add(previous, BorderLayout.WEST)
            header.add(next, BorderLayout.EAST)
        }
        panel.add(header, BorderLayout.NORTH)
    }
    val caption = if (available.size > 1) message(if (browser) "vision.inspect" else "vision.bindings")
        else "$title · #${preferred.event.id} · ${preferred.site.path.substringAfterLast('/')}"
    val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, content.tree)
        .setTitle(caption).setResizable(true).setMovable(true).setRequestFocus(true).createPopup()
    content.popup = popup
    val watcher = project.service<InspectionTasks>().observe {
        project.service<RuntimeIndex>().snapshots.first { snapshot ->
            if (!ProjectTrust.isTrusted(project)) true
            else if (available is IndexedChoices) snapshot !== available.snapshot
            else available.any { snapshot.fragments[it.site.path] !== it.fragment }
        }
        popup.cancel()
    }
    Disposer.register(popup) { watcher.cancel() }
    content.select(preferred)
    return popup
}

private class BindingItem(val choice: CaptureChoice, private val label: String) {
    override fun toString() = label
}

/** Materialize one bounded page. Selecting a row alone never starts replay. */
private class BindingBrowser(project: Project, private val editor: Editor) : InspectionPanel(project) {
    private val previous = JButton(message("vision.priorSlots"))
    private val next = JButton(message("vision.moreSlots"))
    private val details = JBCheckBox(message("vision.details"))
    private val inspect = JButton()
    private lateinit var event: CaptureChoice
    private var rows: BindingRows? = null
    private var start = 0

    private fun selected() = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? BindingItem)?.choice

    private fun open() {
        val choice = selected() ?: return
        popup.cancel()
        if (choice.current(project)) inspectBindings(editor, listOf(choice))
    }

    init {
        toolbar.add(previous)
        toolbar.add(next)
        toolbar.add(details)
        toolbar.add(JButton(message("vision.pipeline")).apply {
            addActionListener {
                popup.cancel()
                showPipeline(editor, event)
            }
        })
        toolbar.add(inspect)
        inspect.isVisible = false
        inspect.addActionListener { open() }
        tree.addTreeSelectionListener {
            val choice = selected()
            inspect.isVisible = choice != null
            inspect.text = if (choice?.resource?.kind == "Texture") message("gpu.action.texture") else message("gpu.action.buffer")
        }
        tree.registerKeyboardAction({ open() }, KeyStroke.getKeyStroke("ENTER"), WHEN_FOCUSED)
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e) && tree.getPathForLocation(e.x, e.y) != null) open()
            }
        })
        previous.addActionListener {
            val page = rows ?: return@addActionListener
            if (start > 0) display(page, start - HISTORY_PAGE) else load(page.detail.descriptorOffset - 1024, true)
        }
        next.addActionListener {
            val page = rows ?: return@addActionListener
            if (start + HISTORY_PAGE < page.size) display(page, start + HISTORY_PAGE)
            else load(page.detail.descriptorOffset + 1024)
        }
        details.addActionListener { rows?.let { display(it, start) } }
    }

    override fun select(choice: CaptureChoice) {
        event = choice.at(-1)
        rows = null
        load(0)
    }

    private fun load(offset: Int, last: Boolean = false) {
        val choice = event
        val summary = choice.event
        request.cancel()
        if (!summary.incomplete && summary.accesses.size + summary.descriptors.size <= HISTORY_PAGE) {
            display(choice.bindingRows(), 0)
            return
        }
        val previousPage = rows
        rows = null
        tree.model = DefaultTreeModel(DefaultMutableTreeNode())
        previous.isVisible = false
        next.isVisible = false
        status.text = message("vision.reading")
        request.load(choice, { reason ->
            if (previousPage != null && choice.current(project) && ProjectTrust.isTrusted(project)) {
                display(previousPage, start)
            }
            status.text = reason
        }, {
            val expanded = if (summary.incomplete && summary.shaders.isNotEmpty()) {
                try {
                    project.service<TexturePreviews>().preview(choice.site.path, choice.fragment.digest,
                        RenderDocOperation.Bindings(summary, choice.fragment.frame.shaders, offset))
                } catch (failure: IOException) {
                    if (previousPage != null) throw failure
                    summary
                }
            } else summary
            withContext(Dispatchers.Default) { BindingRows(choice, expanded) }
        }) {
            display(it, if (last) (it.size - 1).coerceAtLeast(0) / HISTORY_PAGE * HISTORY_PAGE else 0)
        }
    }

    private fun display(page: BindingRows, first: Int) {
        rows = page
        start = first
        val detail = page.detail
        val end = minOf(first + HISTORY_PAGE, page.size)
        previous.isVisible = first > 0 || detail.descriptorOffset > 0
        next.isVisible = end < page.size || detail.descriptors.size == 1024 && detail.descriptorOffset + 1024 < detail.descriptorCount
        val root = DefaultMutableTreeNode()
        val groups = linkedMapOf<String, DefaultMutableTreeNode>()
        fun group(name: String) = groups.getOrPut(name) { DefaultMutableTreeNode(name).also(root::add) }
        if (first == 0 && detail.descriptorOffset == 0) {
            for ((_, blockName, _, fields) in detail.push) {
                val parent = DefaultMutableTreeNode(blockName.ifBlank { message("vision.push") })
                group(message("vision.constants")).add(parent)
                for ((name, _, value, byteOffset) in fields) {
                    val offset = if (details.isSelected && byteOffset >= 0) "+$byteOffset   " else ""
                    parent.add(DefaultMutableTreeNode("$offset$name  =  $value"))
                }
            }
        }
        for (index in first until end) {
            val choice = page.choiceAt(index)
            val category = when (choice?.resource?.kind) {
                "Texture" -> message("vision.textures")
                "Buffer" -> message("vision.buffers")
                else -> message("vision.bindings")
            }
            val label = when {
                details.isSelected -> page[index].cells.filter(String::isNotBlank).joinToString(" · ")
                choice != null -> choice.resourceLabel()
                else -> page[index].cells.let { it[3].ifBlank { it[1] } + " · " + it[2] }
            }
            val item = if (choice?.resource == null) label else BindingItem(choice, label)
            group(category).add(DefaultMutableTreeNode(item))
        }
        tree.model = DefaultTreeModel(root)
        for (i in root.childCount - 1 downTo 0) tree.expandRow(i)
        status.text = buildList {
            if (page.size > HISTORY_PAGE) add("${first + 1}–$end / ${page.size}")
            if (detail.descriptorCount > detail.descriptors.size && detail.descriptors.isNotEmpty()) {
                val from = detail.descriptorOffset + 1
                add("${message("vision.bindings")} $from–${from + detail.descriptors.size - 1} / ${detail.descriptorCount}")
            }
            if (detail.bindingCoverage.isNotEmpty()) add(message("vision.partial"))
            if (detail.constantCoverage.isNotEmpty()) add(message("vision.partialConstants"))
            if (root.childCount == 0) add(message("vision.unavailable"))
        }.joinToString(" · ")
    }
}
