package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager

/** Ordinals in recording order. No references to a workspace, project or editor. */
internal class ConnectionIndex(history: CaptureHistory, byReader: Boolean) {
    private val events = history.byEvent
    private val starts: IntArray
    private val order: IntArray?
    private val sparse: Map<Long, List<Int>>?

    init {
        val edges = history.connections
        val count = history.capture.analysis.events.size
        fun id(index: Int) = if (byReader) edges.event(index).id else checkNotNull(edges.version(index).writer).event
        if (edges.size < count / 16 || edges.isEmpty()) {
            sparse = edges.indices.groupBy(::id)
            starts = IntArray(0)
            order = null
        } else {
            sparse = null
            starts = IntArray(count + 1)
            // Reads are already contiguous. For writers, count end offsets and fill backwards.
            val shift = if (byReader) 1 else 0
            for (i in edges.indices) {
                if (i % 4096 == 0) ProgressManager.checkCanceled()
                starts[events.position(id(i)) + shift]++
            }
            for (index in 1..count) starts[index] += starts[index - 1]
            order = if (byReader) null else IntArray(edges.size).also { permutation ->
                for (index in edges.indices.reversed()) {
                    if (index % 4096 == 0) ProgressManager.checkCanceled()
                    val event = events.position(id(index))
                    permutation[--starts[event]] = index
                }
            }
        }
    }

    fun <T> lookup(id: Long, edges: List<T>): List<T>? {
        val bucket = sparse?.get(id)
        if (sparse != null && bucket == null) return null
        val event = events.position(id)
        if (event < 0) return null
        val start = if (bucket == null) starts[event] else 0
        val end = bucket?.size ?: starts[event + 1]
        if (start == end) return null
        if (bucket == null && order == null) return edges.subList(start, end)
        return object : AbstractList<T>() {
            override val size = end - start
            override fun get(index: Int): T {
                if (index !in indices) throw IndexOutOfBoundsException(index)
                return edges[bucket?.get(index) ?: checkNotNull(order)[start + index]]
            }
        }
    }
}
