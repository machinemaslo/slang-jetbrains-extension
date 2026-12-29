package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import slanglsp.SlangBundle.message
import slanglsp.editor.inlay.SelectedEvent
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.renderdoc.AccessMode

internal fun selectEvent(editor: Editor, choice: CaptureChoice) {
    val project = editor.project ?: return
    if (editor.isDisposed || project.isDisposed || !choice.current(project)) return
    project.service<SelectedEvent>().inspect(choice.fragment, choice.site)
}

internal fun chooseEvent(editor: Editor, choices: List<CaptureChoice>) {
    val project = editor.project ?: return
    val events = if (choices is IndexedChoices) choices.events()
    else choices.filter { it.current(project) }.distinctBy { it.site.path to it.event.id }
    if (events.isEmpty()) return
    val selection = project.service<SelectedEvent>()
    val active = if (events is IndexedChoices) events.selected(project)
    else events.indexOfFirst { selection.eventFor(it.fragment) == it.event.id }
    if (events.size == 1 && active < 0) return selectEvent(editor, events.single())
    eventPage(editor, events, active, active.coerceAtLeast(0) / HISTORY_PAGE * HISTORY_PAGE)
}

private fun eventPage(editor: Editor, events: List<CaptureChoice>, active: Int, start: Int) {
    val project = editor.project ?: return
    if (editor.isDisposed || project.isDisposed || !events[start].current(project)) return
    val multiple = if (events is IndexedChoices) events.first().site.path != events.last().site.path
    else events.any { it.site.path != events.first().site.path }
    val items = buildList {
        if (start > 0) add(-2)
        addAll(start until minOf(start + HISTORY_PAGE, events.size))
        if (start + HISTORY_PAGE < events.size) add(-3)
        if (events.size > HISTORY_PAGE) add(-4)
        if (active >= 0) {
            add(-5)
            add(-6)
            add(-1)
        }
    }
    val step = object : BaseListPopupStep<Int>(message("vision.select"), items) {
        override fun isSpeedSearchEnabled() = true
        override fun getDefaultOptionIndex() = items.indexOf(active).takeIf { active >= 0 && it >= 0 } ?: items.indexOf(start)

        override fun getTextFor(value: Int): String {
            when (value) {
                -1 -> return message("vision.clear")
                -2 -> return message("vision.previous")
                -3 -> return message("vision.next")
                -4 -> return message("vision.search")
                -5 -> return message("vision.inspect")
                -6 -> return message("vision.pipeline")
            }
            val choice = events[value]
            val label = choice.label(false) + if (multiple) " · ${choice.site.path}" else ""
            return if (value == active) message("vision.selected", label) else label
        }

        override fun onChosen(selectedValue: Int, finalChoice: Boolean) = doFinalStep {
            if (project.isDisposed || editor.isDisposed) return@doFinalStep
            when (selectedValue) {
                -1 -> project.service<SelectedEvent>().clearSelection()
                -2 -> eventPage(editor, events, active, start - HISTORY_PAGE)
                -3 -> eventPage(editor, events, active, start + HISTORY_PAGE)
                -4 -> searchEvents(editor, events)
                -5 -> inspectBindings(editor, listOf(events[active]), overview = true)
                -6 -> showPipeline(editor, events[active])
                else -> selectEvent(editor, events[selectedValue])
            }
        }
    }
    JBPopupFactory.getInstance().createListPopup(step).showInBestPositionFor(editor)
}

private fun searchEvents(editor: Editor, events: List<CaptureChoice>) {
    val project = editor.project ?: return
    val text = Messages.showInputDialog(project, message("vision.search"), message("vision.select"), null)
        ?.trim()?.takeIf { it.isNotEmpty() } ?: return
    val number = text.removePrefix("#").toLongOrNull()
    project.service<InspectionTasks>().observe {
        val results = withContext(Dispatchers.Default) {
            if (number != null && events is IndexedChoices) return@withContext events.numbered(number)
            events.filter {
                ensureActive()
                if (number != null) it.event.id == number else it.event.marker.contains(text, ignoreCase = true)
            }
        }
        if (!editor.isDisposed && results.isNotEmpty()) eventPage(editor, results, -1, 0)
    }
}

internal const val HISTORY_PAGE = 64

internal fun <T> showPage(
    editor: Editor, title: String, rows: List<T>,
    label: (T) -> String, enabled: (T) -> Boolean = { true },
    start: Int = 0, choose: (T) -> Unit,
) {
    if (editor.isDisposed || start !in rows.indices) return
    val items = buildList {
        if (start > 0) add(-1)
        addAll(start until minOf(start + HISTORY_PAGE, rows.size))
        if (start + HISTORY_PAGE < rows.size) add(-2)
    }
    val step = object : BaseListPopupStep<Int>(title, items) {
        override fun isSpeedSearchEnabled() = true
        override fun isSelectable(value: Int) = value < 0 || enabled(rows[value])
        override fun getTextFor(value: Int) = when (value) {
            -1 -> message("vision.previous")
            -2 -> message("vision.next")
            else -> label(rows[value])
        }

        override fun onChosen(selectedValue: Int, finalChoice: Boolean) = doFinalStep {
            when (selectedValue) {
                -1 -> showPage(editor, title, rows, label, enabled, start - HISTORY_PAGE, choose)
                -2 -> showPage(editor, title, rows, label, enabled, start + HISTORY_PAGE, choose)
                else -> if (!editor.isDisposed) choose(rows[selectedValue])
            }
        }
    }
    JBPopupFactory.getInstance().createListPopup(step).showInBestPositionFor(editor)
}

/** Only expand one page of the indexed resource timeline, including copies and clears. */
internal fun CaptureChoice.history(start: Int): List<CaptureChoice> {
    val id = access?.resource ?: return emptyList()
    val timeline = fragment.queries.history(id)
    if (start !in timeline.indices) return emptyList()
    return buildList {
        for (index in start until minOf(timeline.size, start + HISTORY_PAGE)) {
            val item = timeline[index]
            for ((ordinal, usage) in item.accesses.withIndex()) {
                if (usage.resource != id || usage.mode == AccessMode.BARRIER) continue
                add(CaptureChoice(fragment, CapturedSite(site.path, item.id, ordinal)))
            }
        }
    }
}

internal fun showHistory(editor: Editor, choices: List<CaptureChoice>) {
    val project = editor.project ?: return
    project.service<InspectionTasks>().observe {
        val resources = withContext(Dispatchers.Default) {
            val candidates = if (choices is IndexedChoices) choices.inContext(project, summarize = true)
                else choices.filter { it.resource != null && it.current(project) }.inContext(project)
            candidates.asSequence().filter {
                ensureActive()
                it.resource != null && it.current(project)
            }.distinctBy { it.site.path to it.resource?.id }.toList()
        }
        if (!editor.isDisposed && !project.isDisposed) chooseResource(editor, resources)
    }
}

private fun chooseResource(editor: Editor, resources: List<CaptureChoice>) {
    if (resources.isEmpty()) return
    if (resources.size == 1) return historyPage(editor, resources.single(), 0)
    showPage(editor, message("vision.history"), resources, label = {
        "${it.label(true)} · ${it.resource?.id} · ${it.site.path}"
    }) { historyPage(editor, it, 0) }
}

private fun historyPage(editor: Editor, choice: CaptureChoice, start: Int) {
    val project = editor.project ?: return
    if (editor.isDisposed || project.isDisposed || !choice.current(project)) return
    val rows = choice.history(start)
    val count = choice.fragment.queries.history(choice.access?.resource ?: return).size
    val items = buildList {
        if (start > 0) add(-1)
        addAll(rows.indices)
        if (start + HISTORY_PAGE < count) add(-2)
    }
    if (items.isEmpty()) return
    val step = object : BaseListPopupStep<Int>("${message("vision.history")} · ${choice.resource?.id}", items) {
        override fun isSpeedSearchEnabled() = true
        override fun getTextFor(value: Int) = when (value) {
            -1 -> message("vision.previous")
            -2 -> message("vision.next")
            else -> rows[value].let { "${it.label(false)} · ${it.access?.evidence} · ${it.access?.mode}" }
        }

        override fun onChosen(selectedValue: Int, finalChoice: Boolean) = doFinalStep {
            when (selectedValue) {
                -1 -> historyPage(editor, choice, start - HISTORY_PAGE)
                -2 -> historyPage(editor, choice, start + HISTORY_PAGE)
                else -> if (!editor.isDisposed && !project.isDisposed) inspectBindings(editor, listOf(rows[selectedValue]))
            }
        }
    }
    JBPopupFactory.getInstance().createListPopup(step).showInBestPositionFor(editor)
}
