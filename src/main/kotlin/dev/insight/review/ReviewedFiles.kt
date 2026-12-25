package dev.insight.review

import dev.insight.model.ReviewSource
import dev.insight.model.reviewFingerprint

/** Review marks describe evidence, so changed source or patches automatically become unreviewed. */
class ReviewedFiles {
    private var fileKeys: Map<String, String> = emptyMap()
    private val markRevisions = mutableMapOf<String, Int>()
    private val marks = mutableSetOf<String>()
    val keys: Set<String> get() = marks.toSet()
    var revision: Int = 0
        private set
    internal var resetRevision: Int = 0
        private set

    internal fun reset(sources: List<ReviewSource>) {
        resetRevision++
        markRevisions.clear()
        restore(sources, emptySet())
    }

    internal fun restore(
        sources: List<ReviewSource>,
        saved: Set<String> = keys,
    ) {
        fileKeys = sources.associate { it.path to key(it) }
        val currentKeys = fileKeys.values.toSet()
        val restored = saved.intersect(currentKeys)
        revision++
        markRevisions.keys.retainAll(currentKeys)
        for (key in currentKeys) {
            if ((key in marks) != (key in restored)) markRevisions[key] = revision
        }
        marks.clear()
        marks.addAll(restored)
    }

    fun isReviewed(path: String): Boolean = fileKeys[path]?.let { it in marks } == true

    internal fun markRevision(path: String): Int = markRevisions[fileKeys[path]] ?: 0

    fun isReviewed(node: SummaryNode): Boolean = node.files.isNotEmpty() && node.files.all(::isReviewed)

    /** Returns every targeted evidence key, including marks already in the requested local state. */
    fun set(
        paths: List<String>,
        reviewed: Boolean,
    ): List<String> {
        val targeted = paths.mapNotNull(fileKeys::get)
        revision++
        targeted.forEach {
            if (reviewed) marks.add(it) else marks.remove(it)
            markRevisions[it] = revision
        }
        return targeted
    }

    companion object {
        internal fun key(file: ReviewSource): String = reviewFingerprint("reviewed", file.path, file.contentFingerprint)
    }
}
