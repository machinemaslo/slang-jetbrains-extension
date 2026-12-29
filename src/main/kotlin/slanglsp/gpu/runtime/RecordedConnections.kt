package slanglsp.gpu.runtime

import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.Region

private const val BLOCK_SIZE = 1024

/** A view is created only when a caller requests an individual recorded connection. */
internal class RecordedConnection(private val table: RecordedConnections, private val index: Int) {
    val version get() = table.version(index)
    val access get() = table.access(index)
    val consumer get() = Observation(table.event(index).id, access, table.ordinal(index))
    val exactAccess get() = table.exact(index)
    val synchronizedBytes get() = table.ranges(index)

    override fun equals(other: Any?) = other is RecordedConnection && table === other.table && index == other.index
    override fun hashCode() = System.identityHashCode(table) * 31 + index
}

/** Per-edge storage is two references and an ordinal. The sign bit records exact access.
 * Byte ranges have a separate column only in blocks that contain synchronization evidence.
 */
internal class RecordedConnections : AbstractList<RecordedConnection>() {
    private class Block {
        val versions = arrayOfNulls<ResourceVersion>(BLOCK_SIZE)
        val events = arrayOfNulls<FrameEvent>(BLOCK_SIZE)
        val ordinals = IntArray(BLOCK_SIZE)
        var ranges: Array<List<Region>?>? = null
    }

    private val blocks = arrayListOf<Block>()
    private var sealed = false
    override var size = 0
        private set

    fun seal() {
        sealed = true
    }

    fun append(version: ResourceVersion, event: FrameEvent, ordinal: Int, exact: Boolean, ranges: List<Region>) {
        check(!sealed)
        val offset = size % BLOCK_SIZE
        if (offset == 0) blocks.add(Block())
        val block = blocks.last()
        block.versions[offset] = version
        block.events[offset] = event
        block.ordinals[offset] = if (exact) ordinal or Int.MIN_VALUE else ordinal
        if (ranges.isNotEmpty()) {
            val column = block.ranges ?: arrayOfNulls<List<Region>>(BLOCK_SIZE).also { block.ranges = it }
            column[offset] = ranges
        }
        size++
    }

    fun version(index: Int) = checkNotNull(blocks[index / BLOCK_SIZE].versions[index % BLOCK_SIZE])
    fun event(index: Int) = checkNotNull(blocks[index / BLOCK_SIZE].events[index % BLOCK_SIZE])
    fun ordinal(index: Int) = blocks[index / BLOCK_SIZE].ordinals[index % BLOCK_SIZE] and Int.MAX_VALUE
    fun access(index: Int) = event(index).accesses[ordinal(index)]
    fun exact(index: Int) = blocks[index / BLOCK_SIZE].ordinals[index % BLOCK_SIZE] < 0
    fun ranges(index: Int) = blocks[index / BLOCK_SIZE].ranges?.get(index % BLOCK_SIZE).orEmpty()

    override fun get(index: Int): RecordedConnection {
        if (index !in indices) throw IndexOutOfBoundsException(index)
        return RecordedConnection(this, index)
    }
}
