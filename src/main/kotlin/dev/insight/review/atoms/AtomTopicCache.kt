package dev.insight.review.atoms

import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.normalizeTopic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Topic labels shared across review scopes of the same mode, keyed by [AtomUnit.key]. */
internal class AtomTopicCache(
    private val disk: ReviewDiskCache,
    mode: String,
) {
    private val slot = "atom-topics-1:$mode"

    suspend fun load(): Map<String, String> =
        withContext(Dispatchers.IO) {
            disk.preload(slot)
            disk
                .results(slot) { results ->
                    results
                        .getValue(ReviewDiskCache.TOPICS)
                        .mapNotNull { (key, label) ->
                            normalizeTopic(label)?.let { key to it }
                        }.toMap()
                }.orEmpty()
        }

    suspend fun save(
        key: String,
        label: String,
        scopeSize: Int,
    ) {
        withContext(Dispatchers.IO) {
            disk.preload(slot)
            disk.results(slot, save = true) { results ->
                val saved = results.getValue(ReviewDiskCache.TOPICS)
                saved.remove(key)
                saved[key] = label
                val oldest = saved.keys.iterator()
                repeat((saved.size - maxOf(ReviewCacheSession.MAX_ENTRIES, scopeSize)).coerceAtLeast(0)) {
                    oldest.next()
                    oldest.remove()
                }
            }
        }
    }
}
