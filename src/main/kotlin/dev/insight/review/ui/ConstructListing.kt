package dev.insight.review.ui

import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructTreeNode
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.buildConstructTree

/** One occurrence as the Browse list shows it. */
internal data class ConstructRangeItem(
    val file: FileConstructs,
    val range: ConstructRange,
    val globalIndex: Int,
    /** Probability that the asked question holds, shown while a rank question filters. */
    val score: Double? = null,
    /** True in the flat ranked list, where no file node names the file. */
    val showPath: Boolean = false,
)

/** A row of the Browse list: a [ConstructDirectoryNode], [ConstructFileNode] or [ConstructRangeItem] with the rows below it. */
internal class ConstructListRow(
    val content: Any,
    val children: List<ConstructListRow> = emptyList(),
)

/** What the filters leave of a scan, in list order. */
internal class ConstructListing(
    /** The occurrences left, which every tab shares. */
    val report: ConstructReport,
    /** The occurrences from top to bottom; each one's [ConstructRangeItem.globalIndex] is its index here. */
    val items: List<ConstructRangeItem>,
    val rows: List<ConstructListRow>,
    /** Null without a rank question. */
    val askStats: ConstructAskStats?,
)

/**
 * Lists [base], a report narrowed by the other filters. With a rank question, [scores] holds the scores found so far and
 * only occurrences reaching [threshold], or accepted by [keep], stay; [byScore] then lists them flat, best first. Without a
 * question [scores] is null and every occurrence is listed in folders.
 */
internal fun constructListing(
    base: ConstructReport,
    scores: Map<Pair<String, ConstructRange>, Double>?,
    threshold: Double,
    byScore: Boolean,
    keep: (Pair<String, ConstructRange>) -> Boolean = { false },
): ConstructListing {
    val filtered = if (scores == null) base else filterReportByScore(base, scores, threshold, keep)
    val items = mutableListOf<ConstructRangeItem>()

    fun itemRow(
        file: FileConstructs,
        range: ConstructRange,
        showPath: Boolean,
    ): ConstructListRow {
        val item = ConstructRangeItem(file, range, items.size, scores?.get(file.path to range), showPath)
        items += item
        return ConstructListRow(item)
    }

    fun folderRows(nodes: List<ConstructTreeNode>): List<ConstructListRow> =
        nodes.map { node ->
            when (node) {
                is ConstructDirectoryNode -> ConstructListRow(node, folderRows(node.children))
                is ConstructFileNode -> ConstructListRow(node, node.file.ranges.map { itemRow(node.file, it, showPath = false) })
            }
        }

    val rows =
        if (scores != null && byScore) {
            filtered.files
                .flatMap { file -> file.ranges.map { file to it } }
                .sortedWith(
                    compareByDescending<Pair<FileConstructs, ConstructRange>> { scores[it.first.path to it.second] }
                        .thenBy { it.first.path }
                        .thenBy { it.second.startLine },
                ).map { (file, range) -> itemRow(file, range, showPath = true) }
        } else {
            folderRows(buildConstructTree(filtered.files))
        }
    val stats = scores?.let { ConstructAskStats(it.size, filtered.totalRanges, base.totalRanges - it.size) }
    return ConstructListing(filtered, items, rows, stats)
}

/** Index of the occurrence [previous] was, after the list changed around it; the first one when it is gone. */
internal fun restoredSelection(
    items: List<ConstructRangeItem>,
    previous: ConstructRangeItem?,
): Int {
    if (previous == null) return 0
    val range = previous.range
    return items
        .indexOfFirst {
            it.file.path == previous.file.path &&
                it.range.startLine == range.startLine &&
                it.range.endLine == range.endLine &&
                it.range.kind == range.kind
        }.coerceAtLeast(0)
}
