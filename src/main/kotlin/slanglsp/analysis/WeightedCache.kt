package slanglsp.analysis

/** An access-order byte budget for completed analysis data. Oversized values bypass the cache. */
internal class WeightedCache<K, V : Any>(private val budget: Long, private val maxEntries: Int = Int.MAX_VALUE) {
    /** Give values that own the same immutable data the same weight object. */
    class SharedWeight(val bytes: Long) {
        init {
            require(bytes > 0)
        }
    }

    private data class Entry<V>(val data: V, val weight: Long, val shared: Set<SharedWeight>)

    private val values = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)
    private val sharedOwners = mutableMapOf<SharedWeight, Int>()
    private var used = 0L

    init {
        require(maxEntries > 0)
    }

    @Synchronized
    operator fun get(key: K): V? = values[key]?.data

    @Synchronized
    fun keys(): List<K> = values.keys.toList()

    @Synchronized
    fun getCurrent(key: K, isCurrent: (V) -> Boolean): V? {
        val entry = values[key] ?: return null
        if (isCurrent(entry.data)) {
            return entry.data
        }
        remove(key)
        return null
    }

    fun put(key: K, data: V, weight: Long, shared: SharedWeight? = null) =
        put(key, data, weight, if (shared == null) emptySet() else setOf(shared))

    @Synchronized
    fun put(key: K, data: V, weight: Long, shared: Set<SharedWeight>) {
        require(weight > 0)

        val sharedWeights = if (shared.isEmpty()) emptySet() else java.util.Set.copyOf(shared)
        remove(key)
        if (!fits(weight, sharedWeights)) return

        // Account for the incoming references before evicting entries. Evicting the last existing
        // owner of a payload must not drop its charge if this entry still needs it.
        var added = weight
        for (payload in sharedWeights) {
            val count = sharedOwners[payload]
            if (count == null) added += payload.bytes
            sharedOwners[payload] = (count ?: 0) + 1
        }
        while (values.size >= maxEntries || used > budget - added) {
            release(values.pollFirstEntry().value)
        }
        values[key] = Entry(data, weight, sharedWeights)
        used += added
    }

    @Synchronized
    fun remove(key: K) {
        values.remove(key)?.let(::release)
    }

    fun removeKeysMatching(matches: (K) -> Boolean) = removeEntriesMatching { key, _ -> matches(key) }

    @Synchronized
    fun removeEntriesMatching(matches: (K, V) -> Boolean) {
        val iterator = values.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (matches(key, entry.data)) {
                release(entry)
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        values.clear()
        sharedOwners.clear()
        used = 0L
    }

    private fun fits(weight: Long, shared: Set<SharedWeight>): Boolean {
        if (weight > budget) return false

        var remaining = budget - weight
        for (payload in shared) {
            if (payload.bytes > remaining) return false
            remaining -= payload.bytes
        }
        return true
    }

    private fun release(entry: Entry<V>) {
        used -= entry.weight
        for (payload in entry.shared) {
            val remaining = sharedOwners.getValue(payload) - 1
            if (remaining == 0) {
                sharedOwners.remove(payload)
                used -= payload.bytes
            } else {
                sharedOwners[payload] = remaining
            }
        }
    }
}
