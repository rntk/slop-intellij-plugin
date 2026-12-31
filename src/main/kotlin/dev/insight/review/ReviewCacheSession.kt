package dev.insight.review

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.diagnostic.thisLogger
import dev.insight.model.ReviewSource
import dev.insight.model.reviewFingerprint

private val LOG = logger<ReviewDiskCache>()

/**
 * The saved results of one review scope, merged across snapshots. Every entry is keyed by its evidence, never by the whole
 * snapshot: a summary by its node key, which covers the files and parts beneath the node, and a topic by its file's path and
 * fingerprint. A changed file therefore misses only its own entries and those of the folders, groups and topics above it.
 */
internal class ReviewCacheSession(
    private val disk: ReviewDiskCache?,
    private val mode: String,
) {
    private var slot = ""

    /** The values last merged per kind; immutable, so an unchanged one is not encoded and merged again on every save. */
    private val lastSaved = HashMap<String, Any>()

    /** Hashed cache keys by their inputs; a run saves the same files and nodes many times. */
    private val keys = HashMap<String, String>()

    // The null stands for the removed per-tab file scope; it keeps the slot format, so earlier saved results are still found.
    private fun slotFor(context: Any) = reviewJson.toJson(listOf(mode, null, context))

    fun isLoaded(context: Any): Boolean = disk == null || disk.isLoaded(slotFor(context))

    /** The slot the last [preload] pinned, held until [load] or [close]; guarded by [preloadLock], as preloads run off the EDT. */
    private var preloaded = ""
    private var preloadToken = 0L
    private val preloadLock = Any()

    /** Pins the slot before reading it, so it is not dropped before [load] pins it on the EDT. */
    suspend fun preload(context: Any) {
        if (disk == null) return
        val next = slotFor(context)
        var pinned = false
        var token = 0L
        val previous =
            synchronized(preloadLock) {
                val previous = preloaded
                if (previous == next) return@synchronized ""
                disk.pin(next)
                preloaded = next
                token = ++preloadToken
                pinned = true
                previous
            }
        if (previous.isNotEmpty()) disk.unpin(previous)
        try {
            disk.preload(next)
        } catch (t: Throwable) {
            if (pinned) {
                val shouldUnpin =
                    synchronized(preloadLock) {
                        if (preloadToken == token && preloaded == next) {
                            preloaded = ""
                            preloadToken++
                            true
                        } else {
                            false
                        }
                    }
                if (shouldUnpin) disk.unpin(next)
            }
            throw t
        }
    }

    fun load(context: Any) {
        val next = slotFor(context)
        if (next != slot) {
            if (slot.isNotEmpty()) disk?.unpin(slot)
            slot = next
            disk?.pin(next)
        }
        releasePreload()
        lastSaved.clear()
    }

    fun close() {
        if (slot.isNotEmpty()) {
            disk?.unpin(slot)
            slot = ""
        }
        releasePreload()
        lastSaved.clear()
    }

    private fun releasePreload() {
        val previous =
            synchronized(preloadLock) {
                preloaded.also {
                    preloaded = ""
                    preloadToken++
                }
            }
        if (previous.isNotEmpty()) disk?.unpin(previous)
    }

    /** Fills nodes without text from saved entries with the same key. A parent is restored only with all its children. */
    fun restoreSummaries(
        name: String,
        current: ReviewSummaries,
    ): ReviewSummaries {
        val saved = saved(name) ?: return current
        val restored =
            current.tree.summarizable
                .filter { current.text(it.id) == null && it.key.isNotEmpty() }
                .mapNotNull { node -> saved[summaryKey(node.key)]?.let(Summary::decode)?.let { node.id to it } }
                .toMap(HashMap())
        // Pre-order reversed visits children first, so a dropped child also drops every ancestor restored above it.
        for (node in current.tree.nodes.asReversed()) {
            if (node.id in restored && node.children.any { it !in restored && current.text(it) == null }) restored.remove(node.id)
        }
        if (restored.isEmpty()) return current
        thisLogger().debug("Restored ${restored.size} of ${current.tree.summarizable.size} $name from the review cache")
        return ReviewSummaries(
            current.tree,
            current.tree.nodes
                .mapNotNull { node -> current.summary(node.id)?.let { node.id to it } }
                .toMap() + restored,
            current.cachedIds + restored.keys,
        )
    }

    fun restoreReviewed(
        current: ReviewedFiles,
        sources: List<ReviewSource>,
        marks: ReviewedMarkStore?,
    ) {
        if (marks != null) disk?.requestLegacyImport(marks)
        val legacy =
            if (marks != null && !marks.isLegacyImported) {
                ReviewDiskCache.legacyKeys(saved(ReviewDiskCache.LEGACY_REVIEWED).orEmpty())
            } else {
                emptySet()
            }
        current.restore(sources, marks?.keys(slot, legacy) ?: current.keys)
    }

    fun savedMarks(marks: ReviewedMarkStore?): Set<String>? = if (slot.isEmpty()) null else marks?.keys(slot)

    /** Apply only this operation so stale tabs cannot discard or resurrect unrelated marks. */
    fun saveReviewed(
        keys: List<String>,
        reviewed: Boolean,
        marks: ReviewedMarkStore?,
    ) {
        if (slot.isNotEmpty()) marks?.set(slot, keys, reviewed, mergeLegacy = disk != null)
    }

    fun restoreTopics(
        current: ReviewTopics,
        name: String = ReviewDiskCache.TOPICS,
    ): ReviewTopics {
        val saved = saved(name) ?: return current
        var restored = current
        for (file in current.files) {
            if (file.path in restored.labels) continue
            val label = saved[topicKey(file)]?.let(::normalizeTopic) ?: continue
            restored =
                runCatching { restored.assign(file.path, label) }
                    .onFailure {
                        rethrowCancellation(it)
                        LOG.debug("Saved topic for ${file.path} no longer applies", it)
                    }.getOrDefault(restored)
        }
        return restored
    }

    /** Regenerate: drops the kinds' entries of every snapshot, since parents elsewhere were condensed from the old texts. */
    fun forget(vararg names: String) {
        if (disk == null || slot.isEmpty()) return
        names.forEach(lastSaved::remove)
        disk.results(slot, save = true) { results -> names.forEach { results[it]?.clear() } }
    }

    fun save(
        summaries: ReviewSummaries,
        topics: ReviewTopics,
        filled: ReviewSummaries,
        grouping: ReviewTopics = ReviewTopics(emptyList()),
        groupingFilled: ReviewSummaries = ReviewSummaries(ReviewSummaryTree(emptyList())),
    ) {
        if (disk == null || slot.isEmpty()) return

        fun texts(value: ReviewSummaries) =
            value.tree.nodes.mapNotNull { node ->
                value.summary(node.id)?.takeIf { node.key.isNotEmpty() }?.let {
                    summaryKey(node.key) to
                        it.encode()
                }
            }

        val changed =
            listOf(
                ReviewDiskCache.SUMMARIES to summaries,
                ReviewDiskCache.TOPICS to topics,
                ReviewDiskCache.FILLED to filled,
                ReviewDiskCache.GROUPING to grouping,
                ReviewDiskCache.GROUPING_FILLED to groupingFilled,
            ).filter { (name, value) -> lastSaved[name] !== value }
        if (changed.isEmpty()) return
        disk.results(slot, save = true) { results ->
            for ((name, value) in changed) {
                merge(results.getValue(name), if (value is ReviewTopics) labels(value) else texts(value as ReviewSummaries))
                lastSaved[name] = value
            }
        }
    }

    /**
     * Saves the label [topics] gave [path] on top of [previous]. Only that label is merged when [previous] is what was last
     * saved; otherwise all are, which also makes the labels restored from disk the newest entries.
     */
    fun saveAssignment(
        name: String,
        previous: ReviewTopics,
        topics: ReviewTopics,
        path: String,
    ) {
        if (disk == null || slot.isEmpty()) return
        val file = topics.file(path)
        val current =
            if (file != null && lastSaved[name] === previous) {
                listOf(topicKey(file) to topics.labels.getValue(path))
            } else {
                labels(topics)
            }
        disk.results(slot, save = true) { results -> merge(results.getValue(name), current, topics.labels.size) }
        lastSaved[name] = topics
    }

    private fun labels(value: ReviewTopics) = value.files.mapNotNull { file -> value.labels[file.path]?.let { topicKey(file) to it } }

    private fun saved(name: String): Map<String, String>? {
        if (disk == null || slot.isEmpty()) return null
        return disk.results(slot) { HashMap(it.getValue(name)) }
    }

    /**
     * The [current] entries become the newest; the oldest entries of other snapshots go first once the slot is full.
     * [keep] is how many entries the current snapshot has in all, when [current] is only part of them.
     */
    private fun merge(
        saved: LinkedHashMap<String, String>,
        current: List<Pair<String, String>>,
        keep: Int = current.size,
    ) {
        current.forEach { (key, text) ->
            saved.remove(key)
            saved[key] = text
        }
        val iterator = saved.entries.iterator()
        var excess = saved.size - maxOf(MAX_ENTRIES, keep)
        while (excess-- > 0) {
            iterator.next()
            iterator.remove()
        }
    }

    private fun topicKey(file: ReviewSource) =
        keys.getOrPut("topic\u0000${file.path}\u0000${file.fingerprint}") { reviewFingerprint("topic", file.path, file.fingerprint) }

    // Prompt and grounding rules changed. Invalidate generated prose without discarding topics or review marks.
    private fun summaryKey(evidenceKey: String) =
        keys.getOrPut("summary\u0000$evidenceKey") { reviewFingerprint("summary-rules-3", evidenceKey) }

    companion object {
        /** Per kind and slot; enough for several snapshots of a large scope, while keeping each save small. */
        const val MAX_ENTRIES = 4_000
    }
}
