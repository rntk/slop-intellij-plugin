package dev.insight.llm

/**
 * Packs [items] in order into request batches: a new batch starts when the current one holds [maxCount] items or
 * adding the next item would exceed [maxWeight]. An item heavier than [maxWeight] still gets a batch of its own.
 */
internal fun <T> packBatches(
    items: List<T>,
    maxCount: Int,
    maxWeight: Int,
    weightOf: (T) -> Int,
): List<List<T>> {
    val result = mutableListOf<List<T>>()
    var current = mutableListOf<T>()
    var weight = 0
    for (item in items) {
        val itemWeight = weightOf(item)
        if (current.isNotEmpty() && (current.size >= maxCount || weight + itemWeight > maxWeight)) {
            result += current
            current = mutableListOf()
            weight = 0
        }
        current += item
        weight += itemWeight
    }
    if (current.isNotEmpty()) result += current
    return result
}
