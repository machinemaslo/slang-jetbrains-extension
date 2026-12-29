package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.ImageUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.CardLayout
import javax.swing.ImageIcon
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTree
import javax.swing.SpinnerNumberModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.inlay.SelectedEvent
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.SourceLocation
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.layoutConflict
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.TexturePreviews

internal fun CaptureChoice.resourceLabel(): String {
    val item = resource ?: return label(true)
    val name = fragment.declarations[access]?.fact?.name ?: item.name.ifBlank { item.id }
    val element = access?.element?.takeIf { it > 0 }?.let { "[$it]" }.orEmpty()
    val size = if (item.kind == "Texture") "${item.width} × ${item.height} · ${item.format}" else {
        val bytes = access?.region?.size?.takeIf { it > 0 } ?: (item.size - (access?.region?.offset ?: 0))
        val binding = access?.let { fragment.frame.shaders[it.shader]?.binding(it) }
        val record = fragment.bufferSources[access]?.type?.substringAfter('<')?.substringBefore('>')
        if (record != null && binding != null && binding.kind != "constant" && binding.stride > 0 &&
            bytes > 0 && bytes % binding.stride == 0L && !binding.layoutConflict(access)
        ) "$record[${bytes / binding.stride}]" else message("vision.bytes", bytes)
    }
    return "$name$element    $size"
}

internal suspend fun CaptureChoice.writer() = withContext(Dispatchers.Default) {
    if (site.ordinal in fragment.versions.history.limitedReads(event.id)) return@withContext null
    val links = fragment.producers[event.id] ?: return@withContext null
    if (links.size > 4096) return@withContext null
    val edge = links.singleOrNull { it.consumer.ordinal == site.ordinal } ?: return@withContext null
    if (!edge.current || edge.confidence != Confidence.VERIFIED) return@withContext null
    fragment.entries[edge.version.writer?.access?.shader]
}

internal class ResourcePanel(project: Project) : InspectionPanel(project) {
    private val selection = project.service<SelectedEvent>()
    private val index = JSpinner()
    private val record = JBLabel(message("vision.record")).apply { labelFor = index }
    private val before = JBCheckBox()
    private val compare = JBCheckBox(message("vision.compareFields"))
    private val changes = JBCheckBox(message("vision.changedOnly"))
    private val details = JBCheckBox(message("vision.details"))
    private val cards = CardLayout()
    private val image = JBLabel().apply { horizontalAlignment = JBLabel.CENTER }
    private val raw = JBTextArea().apply { isEditable = false }
    private val body = JPanel(cards).apply {
        add(scroll, "records")
        add(image, "image")
        add(JBScrollPane(raw), "raw")
        add(JPanel(), "empty")
    }
    private lateinit var selected: CaptureChoice
    private var producer: SourceLocation? = null
    private val writer = ActionLink("") { producer?.let(::go) }
    private val source = ActionLink(message("vision.source")) {
        selected.fragment.declarations[selected.access]?.let { go(SourceLocation(it.path, it.fact.offset)) }
    }
    private val open = ActionLink(message("vision.openEditor")) {
        val choice = observation()
        popup.cancel()
        openTexture(project, choice)
    }
    private var model: RecordTree? = null
    private var adjusting = false
    private var content = "empty"

    init {
        add(body)
        add(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(JPanel(com.intellij.util.ui.WrapLayout(java.awt.FlowLayout.LEADING)).apply {
                add(open)
                add(writer)
                add(source)
                add(details)
            })
        }, BorderLayout.SOUTH)
        toolbar.add(record)
        toolbar.add(index)
        toolbar.add(before)
        toolbar.add(compare)
        toolbar.add(changes)
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree, value: Any, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
            ) {
                val text = value.toString()
                val split = text.indexOf(" → ")
                if (split == -1) append(text)
                else {
                    append(text.substring(0, split + 3))
                    append(text.substring(split + 3), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
            }
        }
        tree.addTreeSelectionListener {
            val rows = model ?: return@addTreeSelectionListener
            val node = tree.selectionPath?.path?.getOrNull(1) as? DefaultMutableTreeNode ?: return@addTreeSelectionListener
            val row = rows.root.getIndex(node)
            if (row >= 0) index.value = rows.record(row)
        }
        index.addChangeListener { if (!adjusting) refresh() }
        before.addActionListener {
            compare.isSelected = false
            refresh()
        }
        compare.addActionListener {
            before.isSelected = false
            refresh()
        }
        changes.addActionListener { refresh() }
        details.addActionListener { showContent() }
    }

    private fun go(location: SourceLocation) {
        popup.cancel()
        selected.navigate(project, location)
    }

    private fun observation() = CaptureChoice(selected.fragment, selected.site, before.isSelected)

    override fun select(choice: CaptureChoice) {
        selected = choice
        val sample = selection.sample?.takeIf { it.instance == choice.fragment.instance && it.site == choice.site }
        val number = sample?.record ?: 0L
        adjusting = true
        index.model = SpinnerNumberModel(number, 0L, number, 1L)
        index.isVisible = false
        record.isVisible = false
        adjusting = false
        before.isVisible = choice.access?.mode == AccessMode.MODIFY
        before.text = message("vision.before", choice.event.id.toString())
        before.isSelected = before.isVisible && choice.selectedPhase(project).before
        compare.isSelected = false
        compare.isVisible = false
        changes.isSelected = false
        source.isVisible = choice.fragment.declarations.containsKey(choice.access)
        open.isVisible = choice.supports(CaptureCommand.TEXTURE, true)
        details.isSelected = false
        refresh()
    }

    private fun showContent() = cards.show(body, if (details.isSelected) "raw" else content)

    private fun refresh() {
        val choice = observation()
        if (!choice.current(project)) return
        val number = index.value as Long
        val paired = compare.isSelected
        val changedOnly = changes.isSelected
        changes.isVisible = paired
        producer = null
        writer.isVisible = false
        details.isVisible = false
        image.icon = null
        model = null
        tree.isEnabled = false
        status.text = message("vision.reading")
        content = "empty"
        raw.text = ""
        showContent()
        val publish = selection.inspect(choice.fragment, choice.site, number, before.isSelected)
        request.load(choice, status::setText, {
            val preview = if (choice.supports(CaptureCommand.TEXTURE, true)) {
                val item = choice.imageRequest(false)
                project.service<TexturePreviews>().load(choice.site.path, choice.fragment.digest, listOf(item))[item]?.image
            } else null
            val sample = if (choice.supports(CaptureCommand.BUFFER, true)) {
                choice.sampleRecord(project, record = number, allowRaw = true, compare = paired, changedOnly = changedOnly)
            } else null
            val location = if (preview != null) choice.writer() else null
            val info = withContext(Dispatchers.Default) {
                buildString {
                    appendLine(choice.label(true))
                    appendLine(choice.resourceLabel())
                    choice.access?.let { appendLine("${it.resource} · ${it.mode}") }
                    choice.synchronizedRanges()?.let { appendLine(it) }
                    val history = choice.fragment.versions.history
                    if (choice.site.ordinal in history.limitedReads(choice.event.id)) {
                        appendLine(history.contributors(choice.event.id, choice.site.ordinal, 16).joinToString { "#${it.event}" })
                    }
                    append(sample?.text.orEmpty())
                }
            }
            InspectionResult(sample, preview, location, info)
        }) { result ->
            raw.text = result.info
            raw.caretPosition = 0
            val sample = result.sample
            val rows = sample?.tree
            val preview = result.preview
            content = when {
                rows != null -> "records"
                preview != null -> "image"
                else -> "raw"
            }
            details.isVisible = content != "raw"
            showContent()
            if (rows != null) {
                tree.model = DefaultTreeModel(rows.finish())
                tree.expandRow(rows.row)
                tree.setSelectionRow(rows.row)
                tree.scrollRowToVisible(rows.row)
                tree.isEnabled = true
                model = rows
                compare.isVisible = choice.access?.mode == AccessMode.WRITE || choice.access?.mode == AccessMode.MODIFY
                if (sample.count > 1 && !index.isVisible) {
                    adjusting = true
                    index.model = SpinnerNumberModel(number, 0L, sample.count - 1, 1L)
                    index.isVisible = true
                    record.isVisible = true
                    adjusting = false
                }
            }
            image.icon = preview?.let(::ImageIcon)
            producer = result.writer
            writer.isVisible = producer != null
            producer?.let { writer.text = message("vision.writer", it.path.substringAfterLast('/')) }
            status.text = when {
                choice.site.ordinal in choice.fragment.versions.history.limitedReads(choice.event.id) -> message("vision.contributors")
                sample == null && preview == null -> message("vision.unavailable")
                else -> ""
            }
            val thumbnail = preview?.let {
                ImageIcon(ImageUtil.scaleImage(it, JBUI.scale(18).toDouble() / maxOf(it.width, it.height)))
            }
            if (sample != null || thumbnail != null) publish(sample?.fields.orEmpty(), thumbnail)
        }
    }
}

private class InspectionResult(
    val sample: RecordSample?, val preview: java.awt.image.BufferedImage?, val writer: SourceLocation?, val info: String,
)
