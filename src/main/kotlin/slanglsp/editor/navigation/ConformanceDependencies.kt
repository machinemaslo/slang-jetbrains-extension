package slanglsp.editor.navigation

import com.intellij.openapi.progress.ProgressManager
import com.intellij.util.containers.Interner
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import java.nio.file.Path
import java.util.IdentityHashMap
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf

/** Source revisions belong to the inventory. Batches refer to them by stable integer IDs. */
internal class ConformanceDependencies private constructor(private val blocks: List<Block>) {
    private data class Block(val number: Int, val bits: Long)
    private val hash = blocks.hashCode()

    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean =
        this === other || other is ConformanceDependencies && hash == other.hash && blocks == other.blocks
    fun intersects(changed: Set<Int>): Boolean = changed.any { id ->
        val index = blocks.binarySearchBy(id ushr 6, selector = Block::number)
        index >= 0 && blocks[index].bits and (1L shl (id and 63)) != 0L
    }

    fun addTo(sources: IntOpenHashSet) {
        for ((number, mask) in blocks) {
            ProgressManager.checkCanceled()
            var bits = mask
            while (bits != 0L) {
                sources.add((number shl 6) + bits.countTrailingZeroBits())
                bits = bits and (bits - 1)
            }
        }
    }

    class Pool {
        private val blocks = Interner.createWeakInterner<Block>()
        private val sets = Interner.createWeakInterner<ConformanceDependencies>()

        fun capture(ids: Iterable<Int>): ConformanceDependencies {
            val masks = Int2LongOpenHashMap()
            for (id in ids) {
                ProgressManager.checkCanceled()
                val number = id ushr 6
                masks.put(number, masks.get(number) or (1L shl (id and 63)))
            }
            val numbers = masks.keys.toIntArray()
            numbers.sort()
            return sets.intern(ConformanceDependencies(numbers.map { blocks.intern(Block(it, masks.get(it))) }))
        }
    }
}

/** Inverts just the changed groups. Sources with the same dependents share one owner set. */
internal class ConformanceSubscribers(
    private val bySource: PersistentMap<Int, PersistentSet<Path>> = persistentHashMapOf(),
) {
    fun affected(sources: Set<Int>): Set<Path> = buildSet {
        for (source in sources) {
            ProgressManager.checkCanceled()
            bySource[source]?.let(::addAll)
        }
    }

    fun replace(
        group: Path,
        before: Collection<ConformanceDependencies>,
        after: Collection<ConformanceDependencies>,
    ): ConformanceSubscribers {
        if (before == after) return this

        val previous = IntOpenHashSet()
        val next = IntOpenHashSet()
        before.forEach { it.addTo(previous) }
        after.forEach { it.addTo(next) }
        val subscribers = bySource.builder()
        val added = IdentityHashMap<PersistentSet<Path>, PersistentSet<Path>>()
        val removed = IdentityHashMap<PersistentSet<Path>, PersistentSet<Path>>()
        val previousIds = previous.iterator()
        while (previousIds.hasNext()) {
            ProgressManager.checkCanceled()
            val source = previousIds.nextInt()
            if (source in next) continue

            val owners = subscribers.getValue(source)
            val remaining = removed.getOrPut(owners) { owners.removing(group) }
            if (remaining.isEmpty()) subscribers.remove(source) else subscribers[source] = remaining
        }
        val empty = persistentHashSetOf<Path>()
        val nextIds = next.iterator()
        while (nextIds.hasNext()) {
            ProgressManager.checkCanceled()
            val source = nextIds.nextInt()
            if (source in previous) continue

            val owners = subscribers[source] ?: empty
            subscribers[source] = added.getOrPut(owners) { owners.adding(group) }
        }
        return ConformanceSubscribers(subscribers.build())
    }
}
