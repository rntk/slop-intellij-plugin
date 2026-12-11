package dev.insight.review.ui

import dev.insight.review.AtomGrouping
import dev.insight.review.AtomScope
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.atoms.AtomSummaries

internal data class AtomsFileGeneration(
    val topics: Action?,
    val summaries: Action?,
) {
    class Action(
        val enabled: Boolean,
        val run: () -> Unit,
    )
}

/** What the Atoms page shows: the review's files, their atom summaries so far, and the outline that groups them. */
internal data class AtomsContent(
    val files: List<ReviewSource>,
    /** Summaries of the files unchanged since they were written; null before the first run. */
    val summaries: AtomSummaries?,
    /** The outline the files are grouped by; without labels the files read in path order. */
    val topics: ReviewTopics,
    val grouping: AtomGrouping = AtomGrouping.TOPICS,
    /** Whether the reader can choose between Topics and Grouping (diff reviews). */
    val groupingChoice: Boolean = false,
    val running: Boolean = false,
    val progress: String? = null,
    val message: String? = null,
    val canRun: Boolean = true,
    /** Whether every file in [files] still matches the fingerprint of the saved run. */
    val allFilesCovered: Boolean = true,
    /** The part of the review shown, such as a file or directory; null for the whole review. */
    val scope: AtomScope? = null,
    /** Shared file and folder summaries from Summaries, reused in file and topic preview tabs. */
    val reviewSummaries: ReviewSummaries? = null,
    /** Topic or grouping summaries matching [grouping], reused in topic/group preview tabs. */
    val topicSummaries: ReviewSummaries? = null,
    val fileGeneration: AtomsFileGeneration? = null,
) {
    val complete: Boolean get() = summaries?.complete == true && allFilesCovered

    /** Whether [next] changes the layout or content of the document, as opposed to run status alone. */
    fun changesDocument(next: AtomsContent): Boolean =
        summaries !== next.summaries ||
            !sameFiles(next.files) ||
            topics.labels != next.topics.labels ||
            grouping != next.grouping ||
            groupingChoice != next.groupingChoice ||
            scope != next.scope ||
            reviewSummaries !== next.reviewSummaries ||
            topicSummaries !== next.topicSummaries

    private fun sameFiles(next: List<ReviewSource>): Boolean =
        files === next ||
            (
                files.size == next.size &&
                    files.indices.all { files[it].path == next[it].path && files[it].fingerprint == next[it].fingerprint }
            )
}
