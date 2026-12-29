package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.ui.dsl.builder.panel
import java.awt.BorderLayout
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.image.BufferedImage
import javax.swing.Action
import javax.swing.DefaultComboBoxModel
import javax.swing.ImageIcon
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSlider
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.runtime.Inspection
import slanglsp.gpu.runtime.ShaderBuild
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.previewable
import slanglsp.gpu.runtime.previewBinding
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.RenderDocException

internal class PreviewTarget(
    val choice: CaptureChoice,
    val build: ShaderBuild,
    val stage: String,
    val output: CaptureChoice,
) {
    val downstream = output.access?.shader?.let { key ->
        choice.fragment.versions.verifiedMatch(key)?.build?.takeIf { it.previewable && it.binary != build.binary }
    }

    fun context(): String {
        val destination = if (choice.event.id == output.event.id) "" else " → ${output.label(false)}"
        return "${choice.label(false)}$destination"
    }

    override fun toString() = output.resourceName()

    val binding get() = output.access?.let { output.fragment.declarations[it]?.previewBinding(it) }
}

/** Search upstream from matching outputs only. Two distinct matches are already ambiguous. */
internal suspend fun RuntimeFragment.replacementFor(selected: PreviewTarget): PreviewTarget? {
    val binding = selected.binding ?: return null
    val context = currentCoroutineContext()
    val misses = hashSetOf<Pair<Long, String>>()
    var result: PreviewTarget? = null
    for (site in outputsByBinding[binding].orEmpty()) {
        context.ensureActive()
        val output = CaptureChoice(this, site)
        if (Inspection.entries.none { output.supports(it, true) }) continue
        val root = site.event to checkNotNull(output.access).shader
        if (root in misses) continue
        val pending = ArrayDeque<Pair<Long, String>>()
        val visited = hashSetOf(root)
        pending.add(root)
        val before = result
        while (pending.isNotEmpty()) {
            context.ensureActive()
            val (event, shader) = pending.removeFirst()
            val build = versions.verifiedMatch(shader)?.build
            val entry = entries[shader]
            if (build != null && build.previewable && build.entry == selected.build.entry &&
                build.source == selected.build.source && frame.shaders[shader]?.stage == selected.stage &&
                entry != null && byEvent.getValue(event).shaders.singleOrNull { entries[it] == entry } == shader
            ) {
                if (result != null) return null
                val choice = CaptureChoice(this, site.copy(event = event, ordinal = -1))
                result = PreviewTarget(choice, build, selected.stage, output)
            }
            for ((index, edge) in producers[event].orEmpty().withIndex()) {
                if (index % 1024 == 0) context.ensureActive()
                if (!edge.current || edge.confidence != Confidence.VERIFIED || edge.access.shader != shader) continue
                val writer = edge.version.writer ?: continue
                val next = writer.event to writer.access.shader
                if (next !in misses && visited.add(next)) pending.add(next)
            }
        }
        // A successful upstream path must still be checked for a second, ambiguous output.
        if (result === before) misses.addAll(visited)
    }
    return result
}

internal fun previewTargets(
    choices: List<CaptureChoice>, path: String, offset: Int, checkActive: () -> Unit = {},
) = buildList {
    for (choice in choices) {
        val fragment = choice.fragment
        val key = choice.event.shaders.singleOrNull {
            val entry = fragment.entries[it]
            entry?.path == path && entry.offset == offset
        } ?: continue
        val build = fragment.versions.verifiedMatch(key)?.build?.takeIf { it.previewable } ?: continue
        val stage = fragment.frame.shaders.getValue(key).stage
        val queue = ArrayDeque<Pair<Long, String>>()
        val root = choice.event.id to key
        val visited = hashSetOf(root)
        queue.add(root)
        while (queue.isNotEmpty()) {
            checkActive()
            val (id, shader) = queue.removeFirst()
            val event = fragment.byEvent.getValue(id)
            val site = choice.site.copy(event = id, ordinal = -1)
            for ((ordinal, access) in event.accesses.withIndex()) {
                if (ordinal % 1024 == 0) checkActive()
                if (access.shader != shader || access.mode != AccessMode.WRITE && access.mode != AccessMode.MODIFY) continue
                val output = CaptureChoice(fragment, site.copy(ordinal = ordinal))
                if (output.supports(Inspection.TEXTURE, true) || output.supports(Inspection.BUFFER, true)) {
                    add(PreviewTarget(choice, build, stage, output))
                }
            }
            for ((index, edge) in fragment.consumers[id].orEmpty().withIndex()) {
                if (index % 1024 == 0) checkActive()
                if (edge.version.writer?.access?.shader == shader && edge.current && edge.confidence == Confidence.VERIFIED) {
                    val next = edge.consumer.event to edge.access.shader
                    if (visited.add(next)) queue.add(next)
                }
            }
        }
    }
}

internal fun openPreview(editor: Editor, choices: List<CaptureChoice>, path: String, offset: Int) {
    val project = editor.project ?: return
    if (!ProjectTrust.isTrusted(project)) return
    project.service<InspectionTasks>().observe {
        val targets = withContext(Dispatchers.Default) {
            for (choice in choices) {
                ensureActive()
                if (!choice.current(project)) continue
                val outputs = previewTargets(listOf(choice), path, offset) { ensureActive() }
                    .filter { it.output.resource?.kind == "Texture" }
                if (outputs.isNotEmpty()) return@withContext outputs
            }
            emptyList()
        }
        ensureActive()
        if (editor.isDisposed || !ProjectTrust.isTrusted(project)) return@observe
        if (targets.isEmpty()) {
            com.intellij.codeInsight.hint.HintManager.getInstance().showInformationHint(editor, message("vision.noPreviewOutput"))
        } else if (targets.all { it.choice.current(project) }) LivePreview(project, editor, targets).show()
    }
}

internal class LivePreview(
    private val project: Project,
    private val editor: Editor,
    targets: List<PreviewTarget>,
) : DialogWrapper(project, false, IdeModalityType.MODELESS) {
    private val target = ComboBox(targets.toTypedArray())
    private val context = SimpleColoredComponent()
    private val details = SimpleColoredComponent()
    private val live = JBCheckBox(message("vision.autoUpdate"), true)
    private val mode = ComboBox(arrayOf(message("vision.result"), message("vision.original"), message("vision.diff"), message("vision.split")))
    private val split = JSlider(0, 100, 50)
    private val status = JBLabel()
    private val pixels = JBLabel()
    private val image = JBLabel().apply { horizontalAlignment = javax.swing.SwingConstants.CENTER }
    private val view = JBScrollPane(image)
    private val session = PreviewSession(project)
    private var comparison: Job? = null
    private var differenceImage: BufferedImage? = null
    private var images = emptyList<BufferedImage>()
    private var baseline: PreviewTarget? = null
    private var capture = targets.first().choice.site.path
    private var selection = targets.first()
    private var rotating = false
    val panel: JPanel by lazy { buildPanel() }

    init {
        title = message("vision.live")
        target.renderer = object : ColoredListCellRenderer<PreviewTarget>() {
            override fun customizeCellRenderer(
                list: JList<out PreviewTarget>, value: PreviewTarget?, index: Int, selected: Boolean, hasFocus: Boolean,
            ) {
                if (value == null) return
                append(value.output.resourceName())
                if (index >= 0) append("  ${value.context()}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        init()
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                val selected = target.selectedItem as? PreviewTarget ?: return
                if (live.isSelected && (file.path in selected.build.inputs || file.path in selected.downstream?.inputs.orEmpty())) {
                    refresh(true)
                }
            }
        }, disposable)
        val updates = project.service<InspectionTasks>().observe {
            val replacements = project.service<CaptureRegistry>().replacements.filter { it.first == capture }
            replacements.collectLatest { (_, next) ->
                rotating = true
                target.isEnabled = false
                target.model = DefaultComboBoxModel()
                context.clear()
                details.clear()
                capture = next
                clearResult()
                status.text = message("gpu.nav.stale")
                val selected = selection
                val index = project.service<RuntimeIndex>()
                val fragment = withTimeoutOrNull(30.seconds) {
                    index.snapshots.first { next in it.fragments }.fragments.getValue(next)
                } ?: return@collectLatest
                val match = withContext(Dispatchers.Default) { fragment.replacementFor(selected) }
                currentCoroutineContext().ensureActive()
                if (index.snapshot.fragments[next] !== fragment || capture != next) return@collectLatest
                if (match == null) {
                    clearResult()
                    status.text = message("gpu.nav.noMatch")
                } else {
                    val options = withContext(Dispatchers.Default) {
                        val entry = match.choice.event.shaders.singleOrNull {
                            fragment.versions.verifiedMatch(it)?.build === match.build
                        }?.let(fragment.entries::get)
                        if (entry == null) listOf(match) else previewTargets(listOf(match.choice), entry.path, entry.offset) {
                            ensureActive()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (index.snapshot.fragments[next] !== fragment || capture != next) return@collectLatest
                    selection = match
                    showTarget(match)
                    val others = options.filter { it.output.site != match.output.site && it.output.resource?.kind == "Texture" }
                    target.model = DefaultComboBoxModel((listOf(match) + others).toTypedArray())
                    target.isEnabled = true
                    rotating = false
                    refresh(false)
                }
            }
        }
        Disposer.register(disposable) {
            updates.cancel()
            session.close()
            comparison?.cancel()
        }
        target.addActionListener {
            if (rotating) return@addActionListener
            val selected = target.selectedItem as? PreviewTarget ?: return@addActionListener
            selection = selected
            showTarget(selected)
            capture = selected.choice.site.path
            refresh(false)
        }
        live.addActionListener {
            if (live.isSelected) refresh(true) else {
                session.cancel()
                status.text = message("vision.frozen")
            }
        }
        mode.addActionListener { display() }
        split.addChangeListener { image.repaint() }
        image.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val icon = image.icon ?: return
                val x = e.x - (image.width - icon.iconWidth) / 2
                val y = e.y - (image.height - icon.iconHeight) / 2
                if (x !in 0 until icon.iconWidth || y !in 0 until icon.iconHeight) {
                    pixels.text = ""
                    return
                }
                pixels.text = "($x, $y)  " + images.take(2).joinToString(" → ") {
                    "#%06X".format(it.getRGB(x, y) and 0xffffff)
                }
            }
        })
        refresh(false)
    }

    override fun createActions(): Array<Action> {
        setCancelButtonText(message("vision.close"))
        return arrayOf(cancelAction)
    }

    override fun createCenterPanel() = panel

    private fun showTarget(selected: PreviewTarget) {
        context.clear()
        context.accessibleContext.accessibleName = selected.context()
        for (choice in listOf(selected.choice, selected.output).distinctBy { it.event.id }) {
            if (choice !== selected.choice) context.append(" → ")
            context.append(choice.title(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            context.append("  ${choice.context()}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        details.clear()
        for ((label, value, bytes) in selected.output.resourceProperties()) {
            if (value == null) continue
            details.append(label, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            details.append("  $value")
            if (bytes) details.append(" ${message("vision.byteUnit")}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            details.append("    ")
        }
    }

    private fun buildPanel() = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        preferredSize = JBUI.size(720, 510)
        border = JBUI.Borders.empty(6, 10, 8, 10)
        target.accessibleContext.accessibleName = message("vision.output")
        mode.accessibleContext.accessibleName = message("vision.compare")
        split.accessibleContext.accessibleName = message("vision.split")
        showTarget(selection)
        val controls = panel {
            row(message("vision.output")) {
                cell(target)
                cell(context)
            }
            row(message("vision.compare")) {
                cell(mode)
                cell(split)
                cell(live)
                button(message("vision.reset")) {
                    live.isSelected = false
                    refresh(false)
                }
            }
        }
        add(controls, BorderLayout.NORTH)
        add(view)
        add(JPanel(BorderLayout()).apply {
            add(details, BorderLayout.NORTH)
            add(status)
            add(pixels, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
    }

    private fun display() {
        split.isVisible = mode.selectedIndex == 3 && images.isNotEmpty()
        if (images.isEmpty()) {
            return
        }
        val pair = images
        image.icon = when (mode.selectedIndex) {
            2 -> differenceImage?.let(::ImageIcon) ?: run {
                if (comparison?.isActive != true) {
                    comparison = project.service<InspectionTasks>().observe {
                        val result = withContext(Dispatchers.Default) { difference(pair[0], pair[1]) }
                        ensureActive()
                        if (images !== pair) return@observe
                        differenceImage = result
                        if (mode.selectedIndex == 2) image.icon = ImageIcon(result)
                    }
                }
                null
            }
            3 -> object : ImageIcon(pair[0]) {
                override fun paintIcon(c: java.awt.Component, g: java.awt.Graphics, x: Int, y: Int) {
                    super.paintIcon(c, g, x, y)
                    val cut = iconWidth * split.value / 100
                    val clipped = g.create(x + cut, y, iconWidth - cut, iconHeight)
                    try {
                        clipped.drawImage(pair[1], -cut, 0, c)
                    } finally {
                        clipped.dispose()
                    }
                }
            }
            else -> ImageIcon(pair[if (mode.selectedIndex == 0) 1 else 0])
        }
    }

    private fun clearResult() {
        session.cancel(clear = true)
        comparison?.cancel()
        differenceImage = null
        images = emptyList()
        image.icon = null
        pixels.text = ""
        baseline = null
    }

    private fun refresh(edit: Boolean) {
        if (rotating) return
        val selected = target.selectedItem as? PreviewTarget ?: return
        if (selected.choice.site.path != capture) return
        if (baseline !== selected) clearResult()
        val stamp = editor.document.modificationStamp
        pixels.text = ""
        status.text = message("vision.loading")
        session.refresh(selected, live.isSelected, edit,
            valid = {
                !editor.isDisposed && editor.document.modificationStamp == stamp &&
                    target.selectedItem === selected && capture == selected.choice.site.path
            },
            publish = { result ->
                comparison?.cancel()
                differenceImage = null
                images = result.images
                baseline = result.target
                display()
                status.text = if (result.modified) message("vision.modified") else message("vision.original")
            },
            failed = { failure ->
                val reason = if (failure is RenderDocException) failure.detail else failure.message.orEmpty()
                status.text = "${message("vision.failed")} ${reason.take(130)}"
            },
        )
    }
}
