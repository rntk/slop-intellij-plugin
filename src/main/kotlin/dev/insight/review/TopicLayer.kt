package dev.insight.review

import dev.insight.model.ReviewSource

/**
 * Summaries over the tree of a topic assignment. The tree covers the whole review, so [follow] only notes the new topics
 * and the next read of [value] rebuilds it once, however many files were assigned in between. EDT only.
 */
internal class TopicTreeSummaries(
    topics: ReviewTopics,
    private val tree: (ReviewTopics) -> ReviewSummaryTree,
) {
    private var pending: ReviewTopics? = null

    /** The last built value, possibly over the tree of earlier topics. */
    var built = ReviewSummaries(tree(topics))
        private set

    var value: ReviewSummaries
        get() {
            build()
            return built
        }
        set(next) {
            built = next
            pending = null
        }

    fun follow(topics: ReviewTopics) {
        pending = topics
    }

    /** Moves to the followed topics now, as at the end of a run, so summaries passed up to new topics can be saved. */
    fun build() {
        pending?.let {
            built = built.retainedIn(tree(it))
            pending = null
        }
    }
}

/**
 * A topic assignment, the summaries over its tree and the [ReviewDiskCache] kinds both are saved as. The Topics and
 * Grouping views each have one. [persist] saves the whole review. EDT only.
 */
internal class TopicLayer(
    private val disk: ReviewCacheSession,
    private val topicsKind: String,
    private val summariesKind: String,
    private val tree: (ReviewTopics) -> ReviewSummaryTree,
    private val persist: () -> Unit,
) {
    var topics = ReviewTopics(emptyList())
        private set
    private val treeSummaries = TopicTreeSummaries(topics, tree)
    var summaries: ReviewSummaries by treeSummaries::value

    /** The summaries as last built, so a save during a run does not rebuild their tree. */
    val builtSummaries: ReviewSummaries get() = treeSummaries.built

    /** Whether every topic is summarized; true without topics, as there is nothing to summarize. */
    val summarized: Boolean get() = topics.labels.isEmpty() || summaries.complete

    /** Moves to the files of a new revision, keeping what still applies unless [reset]. */
    fun move(
        files: List<ReviewSource>,
        reset: Boolean,
    ) {
        topics = if (reset) ReviewTopics(files) else topics.retainedIn(files)
        summaries = tree(topics).let { if (reset) ReviewSummaries(it) else summaries.retainedIn(it) }
    }

    /** Fills in what the loaded cache slot holds. */
    fun restore() {
        topics = disk.restoreTopics(topics, topicsKind)
        summaries = disk.restoreSummaries(summariesKind, summaries.retainedIn(tree(topics)))
    }

    /** Starts a run over [files]: an incomplete assignment is continued, a complete one is generated again. */
    fun start(files: List<ReviewSource>) {
        if (!topics.complete) return
        move(files, reset = true)
        disk.forget(topicsKind, summariesKind)
        persist()
    }

    fun assign(
        path: String,
        label: String,
    ): ReviewTopics {
        val previous = topics
        val next = previous.assign(path, label)
        topics = next
        treeSummaries.follow(next)
        disk.saveAssignment(topicsKind, previous, next, path)
        if (next.complete) {
            treeSummaries.build()
            persist()
        }
        return next
    }

    /** Seeds the tree with the [ordinary] summaries of the same files and parts before the missing ones are written. */
    fun seed(ordinary: ReviewSummaries): ReviewSummaries {
        summaries = seedTopicSummaries(summaries, ordinary)
        persist()
        return summaries
    }
}
