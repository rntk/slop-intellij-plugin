package dev.insight.review

/**
 * A generation pipeline a review runs in the background, outside its chat: from the view that shows its result, or scheduled
 * from the Start page. [ReviewPipelineQueue] runs scheduled ones one by one, in this order: file summaries come before the
 * topic and grouping summaries that reuse them.
 */
internal enum class ReviewPipeline(
    val label: String,
    val tooltip: String,
    /** The pipeline reads a diff, so only diff reviews offer it. */
    private val diffOnly: Boolean = false,
) {
    SUMMARIES("Summaries", "Summarize every file and folder, up to the whole review"),
    TOPICS("Topics", "Classify every file by code subsystem and capability"),
    TOPIC_SUMMARIES("Fill topic summaries", "Fill missing summaries for every topic and subtopic"),
    GROUPING("Grouping", "Group every changed file by shared change cause and affected code", diffOnly = true),
    GROUPING_SUMMARIES("Fill grouping summaries", "Fill missing summaries for every group and subgroup", diffOnly = true),
    ATOMS("Atoms", "Summarize every change and declaration of the whole review in brief, linked sentences"),
    WALKTHROUGH("Walkthrough", "Trace what caused each change and what it leads to", diffOnly = true),
    ;

    /** The background progress title of a run; [subject] is the review's evidence vocabulary, "code" or "change". */
    fun progressTitle(subject: String): String =
        when (this) {
            SUMMARIES, TOPIC_SUMMARIES, GROUPING_SUMMARIES -> "Generating $subject summaries"
            TOPICS -> "Generating $subject topics"
            GROUPING -> "Generating $subject grouping"
            ATOMS -> "Generating $subject atoms"
            WALKTHROUGH -> "Walking through the $subject"
        }

    /** The pipeline whose result this one fills in, so the Start page shows it beneath; null for a pipeline of its own. */
    val follows: ReviewPipeline? get() =
        when (this) {
            TOPIC_SUMMARIES -> TOPICS
            GROUPING_SUMMARIES -> GROUPING
            else -> null
        }

    companion object {
        /** Grouping and Walkthrough are available for diff reviews; Atoms for both. */
        val code: List<ReviewPipeline> = entries.filterNot { it.diffOnly }
        val diff: List<ReviewPipeline> = entries

        /** Persisted [selection] text: pipeline names separated by commas; unknown names are dropped. */
        fun parse(text: String?): Set<ReviewPipeline> =
            text.orEmpty().split(',').mapNotNullTo(linkedSetOf()) { name -> entries.firstOrNull { it.name == name.trim() } }

        fun format(selection: Collection<ReviewPipeline>): String = selection.sortedBy { it.ordinal }.joinToString(",") { it.name }
    }
}

/**
 * Pipelines scheduled to run one after another. Each starts at most once per [schedule]: one that stops or fails is not
 * retried, so the next one still runs. A pipeline that is already done when its turn comes is skipped.
 */
internal class ReviewPipelineQueue {
    private val pending = sortedSetOf<ReviewPipeline>()
    val scheduled: Set<ReviewPipeline> get() = pending.toSet()

    /** Adds [pipelines] to those still waiting. */
    fun schedule(pipelines: Collection<ReviewPipeline>) {
        pending += pipelines
    }

    fun clear() = pending.clear()

    /**
     * The pipeline to start now, removed from the queue; null while not [ready] or when nothing is left. Pipelines [done]
     * reports finished are dropped on the way.
     */
    fun next(
        ready: Boolean,
        done: (ReviewPipeline) -> Boolean,
    ): ReviewPipeline? {
        if (!ready) return null
        while (pending.isNotEmpty()) {
            val first = pending.first()
            pending.remove(first)
            if (!done(first)) return first
        }
        return null
    }
}
