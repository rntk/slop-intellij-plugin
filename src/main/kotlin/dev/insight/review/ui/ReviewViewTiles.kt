package dev.insight.review.ui

import com.intellij.openapi.diagnostic.thisLogger
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import java.util.Locale

private val TILE_WORD_BOUNDARY = Regex("([a-z0-9])([A-Z])")
private val TILE_SEPARATOR = Regex("[^a-z0-9]+")

/**
 * One view of a review, shown as a tile of the review's [ReviewTileGrid]: the canvas page it opens, its [label], what the
 * page shows, and the [stats] on its tile. [stats] runs on the EDT and reads only values already in memory; see
 * [ReviewWorkspace.scheduleTileRefresh].
 *
 * A non-null [subViews] makes the view a category: its tile opens a [ReviewCategoryScreen] titled [label] with [tooltip] as its
 * hint and a tile per subview. A category's [key] is a [CanvasTabKey.CategoryKey], which [ReviewWorkspace.openView] relies on.
 */
internal class ReviewViewOption(
    val key: CanvasTabKey,
    val label: String,
    val tooltip: String,
    val subViews: List<ReviewViewOption>? = null,
    val stats: () -> List<ReviewTileStat> = { emptyList() },
) {
    init {
        // Logged rather than thrown (the log fails tests), so a drifted declaration cannot take a review down.
        if ((subViews != null) != (key is CanvasTabKey.CategoryKey)) {
            val problem = if (subViews != null) "has subviews but is not a CategoryKey" else "is a CategoryKey without subviews"
            thisLogger().error("Review view $key $problem")
        }
    }

    override fun toString() = label
}

/** The tile that opens the Start page, where the review's source is chosen. */
internal const val SOURCE_TILE = "source"

/** The tile that shows the review's chat in the side panel. */
internal const val CHAT_TILE = "chat"

/**
 * The stable id of the tile of the view on [key]'s page: "view-summaries", "view-deep-topics", "view-summary-split", …. An enum page
 * adds its class, as constants repeat across enums: "view-metric-page-trend".
 */
internal fun viewTileId(key: CanvasTabKey): String {
    val name = if (key is Enum<*>) "${key.javaClass.simpleName}-${key.name}" else key.toString()
    return "view-" +
        name
            .replace(TILE_WORD_BOUNDARY, "\$1-\$2")
            .lowercase(Locale.ROOT)
            .replace(TILE_SEPARATOR, "-")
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

/**
 * Loads a review's source on demand while the hub shows only its listing: [start] begins the load, [isLoading] tells
 * whether one is running, and [label] describes the source for the hub's scope line.
 */
internal class ReviewSourceLoader(
    val label: () -> String,
    val isLoading: () -> Boolean,
    val start: () -> Unit,
)
