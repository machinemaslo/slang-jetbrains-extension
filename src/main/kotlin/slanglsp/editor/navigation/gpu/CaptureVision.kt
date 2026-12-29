package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.settings.CodeVisionGroupSettingProvider
import com.intellij.codeInsight.codeVision.settings.CodeVisionSettings
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import javax.swing.Icon
import slanglsp.SlangBundle.message
import slanglsp.editor.inlay.SelectedEvent
import slanglsp.gpu.runtime.RouteGroup
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.language.SlangLanguage

private const val GROUP = "slang.gpu.capture"

internal fun captureHintsEnabled() = CodeVisionSettings.getInstance().run {
    codeVisionEnabled && isProviderEnabled(GROUP) && isProviderEnabled("$GROUP.event")
}

internal class VisionSettings : CodeVisionGroupSettingProvider {
    override val groupId = GROUP
    override val groupName get() = message("vision.name")
    override val description get() = message("vision.description")
}

internal class EventVision : CaptureVision("event")
internal class PreviewVision : CaptureVision("preview")

internal abstract class CaptureVision(private val kind: String) : DaemonBoundCodeVisionProvider {
    override val id = "$GROUP.$kind"
    override val groupId = GROUP
    override val name get() = message("vision.name")
    override val defaultAnchor = CodeVisionAnchorKind.Top
    override val relativeOrderings = emptyList<CodeVisionRelativeOrdering>()

    override fun computeForEditor(editor: Editor, file: PsiFile): List<Pair<TextRange, CodeVisionEntry>> {
        if (file.language !== SlangLanguage.INSTANCE) return emptyList()
        val path = file.virtualFile?.path ?: return emptyList()
        val index = file.project.service<RuntimeIndex>()
        val snapshot = index.snapshot
        val rows = snapshot.files[path] ?: return emptyList()
        val document = editor.document
        val stamp = document.modificationStamp
        val result = mutableListOf<Pair<TextRange, CodeVisionEntry>>()
        val selection = file.project.service<SelectedEvent>()
        val selected = selection.siteFor(snapshot)
        val invocation = selected?.copy(ordinal = -1)
        fun hint(offset: Int, text: String, icon: Icon? = null, click: (Editor) -> Unit) {
            if (offset !in 0 until document.textLength) return
            var line = document.getLineNumber(offset)
            // Include the contiguous shader attributes above a declaration.
            val first = maxOf(0, line - 8)
            while (line > first) {
                val previous = document.getLineStartOffset(line - 1)
                val end = document.getLineEndOffset(line - 1)
                if (end - previous > 256 || !document.charsSequence.subSequence(previous, end).trimStart().startsWith("[")) break
                line--
            }
            val range = TextRange(document.getLineStartOffset(line), offset + 1)
            result.add(range to ClickableTextCodeVisionEntry(text, id, { _, target ->
                if (!target.isDisposed && target.document.modificationStamp == stamp && index.file(path) === rows) click(target)
            }, icon))
        }
        fun choices(offset: Int) = captureChoices(file, offset)
        for ((offset, sites) in rows.invocations) {
            val first = invocation?.takeIf { it in sites } ?: sites.firstOrNull() ?: continue
            val fragment = snapshot.fragments[first.path] ?: continue
            val event = fragment.byEvent[first.event] ?: continue
            val key = event.shaders.singleOrNull {
                val entry = fragment.entries[it]
                entry?.path == path && entry.offset == offset
            } ?: continue
            val shader = fragment.frame.shaders[key] ?: continue
            when (kind) {
                "event" -> {
                    val compute = shader.stage == "Compute"
                    val title = when {
                        first == invocation -> "${message(if (compute) "vision.dispatch" else "vision.draw")} #${event.id}"
                        compute -> message("vision.dispatches", sites.size)
                        else -> message("vision.draws", sites.size)
                    }
                    val timing = selection.timing(fragment, event.id)?.let { " · $it" }.orEmpty()
                    hint(offset, title + timing) {
                        chooseEvent(it, choices(offset))
                    }
                }
                "preview" -> if (offset in rows.previews) {
                    hint(offset, message("vision.preview")) { target -> openPreview(target, choices(offset), path, offset) }
                }
            }
        }
        if (kind == "preview") return result
        for (offset in rows.limitedOffsets) {
            if ((rows.destinationCounts[offset] ?: 0) == 0) {
                hint(offset, message("vision.contributors")) { showHistory(it, choices(offset)) }
            }
        }
        for ((offset, routes) in rows.routes) {
            val count = rows.destinationCounts.getValue(offset)
            if (count == 0) continue
            val title = when {
                routes.all { it.outgoing } -> message("vision.readers", count)
                routes.none { it.outgoing } -> message("vision.writers", count)
                else -> message("gpu.links") + ": $count"
            }
            val icon = selected?.takeIf { it in rows.sites[offset].orEmpty() }?.let {
                selection.thumbnail(snapshot.fragments.getValue(it.path), it)
            }
            val label = if (offset in rows.limitedOffsets) "$title · ${message("vision.partialRoutes")}" else title
            hint(offset, label, icon) { target ->
                val events = message("vision.events", rows.eventCounts.getValue(offset))
                showRoutes(target, "$title · $events", routes) { index.file(path) === rows }
            }
        }
        return result
    }
}

private fun showRoutes(editor: Editor, title: String, groups: List<RouteGroup>, current: () -> Boolean) {
    val project = editor.project ?: return
    if (!current() || editor.isDisposed) return
    val names = project.service<RuntimeIndex>().snapshot.fragments.keys.groupingBy { it.substringAfterLast('/') }.eachCount()
    showPage(editor, title, groups, label = { group ->
        val target = group.destination
        val name = if (target == null) message("vision.unmatched") else
            "${target.path.substringAfterLast('/')} · ${target.fact.name}"
        val file = group.capture.substringAfterLast('/')
        val capture = if (names[file] == 1) file else group.capture
        val direction = if (group.outgoing) "→" else "←"
        "$capture · $direction $name   ${group.events.joinToString(" ", limit = 12) { "#$it" }}"
    }, enabled = { it.destination != null }) { group ->
        if (project.isDisposed || !current()) return@showPage
        val target = group.destination ?: return@showPage
        val file = project.service<RuntimeIndex>().file(target.path)?.file ?: return@showPage
        OpenFileDescriptor(project, file, target.fact.offset).navigate(true)
    }
}
