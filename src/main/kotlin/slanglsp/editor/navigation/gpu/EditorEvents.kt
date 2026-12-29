package slanglsp.editor.navigation.gpu

import slanglsp.gpu.runtime.CapturedSite
import slanglsp.renderdoc.AccessMode

internal const val HISTORY_PAGE = 64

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
