package dev.insight.review.ui

import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import java.util.Locale

/**
 * One view of a review, shown as a tile of the review's [ReviewTileGrid]: the canvas page it opens, its [label], what the
 * page shows, and the [stats] on its tile. [stats] runs on the EDT and reads only values already in memory; see
 * [ReviewWorkspace.scheduleTileRefresh].
 */
internal class ReviewViewOption(
    val key: CanvasTabKey,
    val label: String,
    val tooltip: String,
    val stats: () -> List<ReviewTileStat> = { emptyList() },
) {
    override fun toString() = label
}

/** The tile that opens the Start page, where the review's source is chosen. */
internal const val SOURCE_TILE = "source"

/** The tile that shows the review's chat in the side panel. */
internal const val CHAT_TILE = "chat"

/** The stable id of the tile of the view on [key]'s page: "view-summaries", "view-words", … */
internal fun viewTileId(key: CanvasTabKey): String =
    when (key) {
        CanvasTabKey.Summaries -> "view-summaries"
        CanvasTabKey.SummarySplit -> "view-summaries-split"
        CanvasTabKey.SummaryOutline -> "view-summaries-outline"
        CanvasTabKey.SummaryExplorer -> "view-summaries-explorer"
        CanvasTabKey.SummaryTree -> "view-summaries-tree"
        CanvasTabKey.SummaryDiff -> "view-summaries-diff"
        CanvasTabKey.Hierarchy -> "view-hierarchy"
        CanvasTabKey.Document -> "view-document"
        CanvasTabKey.Charts -> "view-charts"
        CanvasTabKey.ChartLines -> "view-charts-lines"
        CanvasTabKey.ChartTree -> "view-charts-tree"
        CanvasTabKey.ChartCircles -> "view-charts-circles"
        CanvasTabKey.ChartRadar -> "view-charts-radar"
        CanvasTabKey.ReportViewer -> "view-report-viewer"
        CanvasTabKey.ErrorHandling -> "view-error-handling"
        CanvasTabKey.Topics -> "view-topics"
        is CanvasTabKey.TopicPage -> "view-topics-${key.name.lowercase(Locale.ROOT)}"
        CanvasTabKey.DeepTopics -> "view-deep-topics"
        is CanvasTabKey.DeepTopicsPage -> "view-deep-topics-${key.name.lowercase(Locale.ROOT)}"
        CanvasTabKey.Grouping -> "view-grouping"
        is CanvasTabKey.GroupingPage -> "view-grouping-${key.name.lowercase(Locale.ROOT)}"
        CanvasTabKey.Atoms -> "view-atoms"
        CanvasTabKey.Wall -> "view-wall"
        CanvasTabKey.Words -> "view-words"
        is CanvasTabKey.CodeWordPage -> "view-words-${key.name.lowercase(Locale.ROOT)}"
        CanvasTabKey.WordChanges -> "view-words-changes"
        CanvasTabKey.DiffOverview -> "view-words-overview"
        CanvasTabKey.WordConstructs -> "view-words-constructs"
        CanvasTabKey.Metrics -> "view-metrics"
        is CanvasTabKey.MetricPage -> "view-metrics-${key.name.lowercase(Locale.ROOT)}"
        CanvasTabKey.Moves -> "view-moves"
        CanvasTabKey.Walkthrough -> "view-walkthrough"
        CanvasTabKey.Heatmap -> "view-heatmap"
        else ->
            "view-" +
                key
                    .toString()
                    .lowercase()
                    .replace(Regex("[^a-z0-9]+"), "-")
                    .trim('-')
    }

/*
 * The stats on the hub's tiles; see [ReviewWorkspace.scheduleTileRefresh]. They are read on the EDT from values a review already
 * holds, so none of these functions loads, parses or counts anything beyond a pass over in-memory collections.
 */

/** "1,234" in the US locale, like the panels' status lines. */
internal fun tileCount(value: Number): String = String.format(Locale.US, "%,d", value)

/** [count] with [one] or [many] as its label. */
internal fun countStat(
    count: Int,
    one: String,
    many: String = "${one}s",
): ReviewTileStat = ReviewTileStat(tileCount(count), if (count == 1) one else many)

/** "written / total" summary nodes; nothing while the tree has no nodes. */
internal fun summaryStats(summaries: ReviewSummaries): List<ReviewTileStat> {
    val nodes = summaries.tree.summarizable
    if (nodes.isEmpty()) return emptyList()
    val written = nodes.count { summaries.text(it.id) != null }
    return listOf(ReviewTileStat("${tileCount(written)} / ${tileCount(nodes.size)}", "summaries written"))
}

/** The distinct labels of [topics], called [label] ("topic" | "group"), and the files they classify; nothing before the first. */
internal fun topicStats(
    topics: ReviewTopics,
    label: String,
): List<ReviewTileStat> {
    if (topics.labels.isEmpty()) return emptyList()
    val classified = topics.labels.size
    return listOf(
        countStat(
            topics.labels.values
                .distinct()
                .size,
            label,
        ),
        ReviewTileStat("${tileCount(classified)} / ${tileCount(topics.files.size)}", "files classified"),
    )
}

/** The messages of a chat, and whether it is replying now; nothing for an empty, idle chat. */
internal fun chatStats(
    messages: Int,
    busy: Boolean,
): List<ReviewTileStat> =
    buildList {
        if (messages > 0) add(countStat(messages, "message"))
        if (busy) add(ReviewTileStat("…", "replying"))
    }

/** How long a review waits after a change before it updates its tiles' stats, so a burst of changes updates them once. */
internal const val TILE_REFRESH_MS = 200
