package dev.insight.review.wall

import dev.insight.review.FileSummaries

internal class WallSummaryState {
    var summaries = FileSummaries()
        private set
    private val opened = mutableSetOf<String>()
    val openedPaths: Set<String> get() = opened

    fun text(path: String): String? = summaries.text(path)

    fun isPending(path: String): Boolean = summaries.isPending(path)

    fun covers(path: String): Boolean = summaries.covers(path)

    fun isShown(path: String): Boolean = path in opened && covers(path)

    fun clearOpened() = opened.clear()

    fun update(incoming: FileSummaries) {
        summaries = incoming
        opened.retainAll(summaries::covers)
    }

    fun setOpened(
        paths: Collection<String>,
        show: Boolean,
    ) {
        if (show) opened.addAll(paths) else opened.removeAll(paths.toSet())
    }

    /** The request may synchronously publish new content through [update]. */
    fun toggle(
        path: String,
        request: () -> Boolean,
    ): Boolean {
        if (opened.remove(path)) return false
        if (!covers(path) && !request()) return false
        opened += path
        return true
    }
}
