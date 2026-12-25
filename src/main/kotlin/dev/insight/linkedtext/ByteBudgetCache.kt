package dev.insight.linkedtext

/**
 * Keeps the most recently used entries within [maxBytes], as estimated by [weigh], and [maxEntries]. An entry over the
 * whole budget is not kept. Not thread-safe.
 */
internal class ByteBudgetCache<K : Any, V : Any>(
    private val maxBytes: Long,
    private val maxEntries: Int,
    private val weigh: (K, V) -> Long,
) {
    private class Entry<V>(
        val value: V,
        val bytes: Long,
    )

    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)
    private var bytes = 0L

    operator fun get(key: K): V? = entries[key]?.value

    operator fun set(
        key: K,
        value: V,
    ) {
        entries.remove(key)?.let { bytes -= it.bytes }
        val added = weigh(key, value)
        if (added > maxBytes) return
        entries[key] = Entry(value, added)
        bytes += added
        val oldest = entries.values.iterator()
        while (bytes > maxBytes || entries.size > maxEntries) {
            bytes -= oldest.next().bytes
            oldest.remove()
        }
    }

    val size: Int get() = entries.size

    fun clear() {
        entries.clear()
        bytes = 0L
    }
}
