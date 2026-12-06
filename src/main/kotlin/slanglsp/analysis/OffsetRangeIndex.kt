package slanglsp.analysis

import com.intellij.openapi.progress.ProgressManager

/** Point queries over ranges sorted by start. Each median stores its subtree's greatest end. */
internal class OffsetRangeIndex<E>(
    private val entries: List<E>,
    private val start: (E) -> Int,
    private val end: (E) -> Int,
    checkCanceled: () -> Unit = ProgressManager::checkCanceled,
) {
    private val subtreeEnds = IntArray(entries.size)

    init {
        fun indexEnds(from: Int, until: Int): Int {
            if (from == until) return -1

            checkCanceled()
            val middle = (from + until) ushr 1
            val maximum = maxOf(end(entries[middle]), indexEnds(from, middle), indexEnds(middle + 1, until))
            subtreeEnds[middle] = maximum
            return maximum
        }
        indexEnds(0, entries.size)
    }

    /** Stops when the visitor accepts a range. Descending order visits later declarations first. */
    fun anyAt(
        offset: Int,
        descending: Boolean = false,
        checkCanceled: () -> Unit = ProgressManager::checkCanceled,
        accept: (E) -> Boolean,
    ): Boolean {
        fun visit(from: Int, until: Int): Boolean {
            if (from == until) return false

            checkCanceled()
            val middle = (from + until) ushr 1
            if (subtreeEnds[middle] <= offset) return false

            val entry = entries[middle]
            val mayMatch = start(entry) <= offset
            if (descending) {
                if (mayMatch && visit(middle + 1, until)) return true
            } else if (visit(from, middle)) {
                return true
            }

            if (mayMatch && offset < end(entry) && accept(entry)) return true
            return if (descending) visit(from, middle) else mayMatch && visit(middle + 1, until)
        }
        return visit(0, entries.size)
    }
}
