package dev.insight.review.ui

import dev.insight.InsightBundle
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.TopicOutline
import dev.insight.review.TopicRailSummaries
import dev.insight.review.TreeRailMode
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.topicOutline
import dev.insight.review.topicReadingSummaries
import dev.insight.review.ui.DocumentColumnsPanel.RailItem

internal class AtomsRailPlan(
    val outline: TopicOutline,
    val depth: Int,
    val items: List<RailItem>,
    val fileSummaries: Map<String, String>,
)

private const val MAX_RAIL_LEVELS = 3

/** Plans the document from a snapshot of the file marks. Mixed marks stay visible in the unviewed filter. */
internal fun atomsRailPlan(
    card: AtomsContent,
    showOnlyUnviewed: Boolean,
    marks: Map<String, Boolean?>,
): AtomsRailPlan {
    val files = if (showOnlyUnviewed) card.files.filter { marks[it.path] != true } else card.files
    val paths = files.mapTo(hashSetOf()) { it.path }
    val topics = ReviewTopics(files, card.topics.labels.filterKeys { it in paths })
    val outline = topicOutline(topics)
    val shared = card.reviewSummaries ?: ReviewSummaries(ReviewSummaryTree(emptyList()))
    val reading =
        if (card.reviewSummaries != null || card.topicSummaries != null) {
            topicReadingSummaries(card.topicSummaries ?: ReviewSummaries(buildTopicSummaryTree(topics)), shared)
        } else {
            null
        }
    val fileSummaries = if (reading != null) reading.fileTexts + shared.fileTexts else emptyMap()
    if (topics.labels.isEmpty()) return AtomsRailPlan(outline, 0, emptyList(), fileSummaries)

    val depth = maxOf(minOf(outline.depth, MAX_RAIL_LEVELS), if (outline.pending != null) 1 else 0)
    val mode = if (card.grouping == AtomGrouping.GROUPING) TreeRailMode.GROUPING else TreeRailMode.TOPICS
    val items =
        topicDocumentRailItems(
            outline,
            depth,
            mode,
            TopicRailSummaries(reading, shared, ignoreBlank = true),
            InsightBundle.message(if (mode == TreeRailMode.GROUPING) "atoms.preview.summary.group" else "atoms.preview.summary.topic"),
            pendingTooltip = InsightBundle.message("atoms.rail.pending.tooltip", card.grouping.label),
        )
    return AtomsRailPlan(outline, depth, items, fileSummaries)
}
