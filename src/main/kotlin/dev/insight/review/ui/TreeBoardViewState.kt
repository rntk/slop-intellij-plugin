package dev.insight.review.ui

import dev.insight.review.TreeRailMode
import java.awt.Point

/**
 * What the reader set on the Tree board, kept while the page is rebuilt. A board takes these up once, when it is
 * made, and writes each change back.
 */
internal class TreeBoardViewState {
    /** Collapsed directories, kept across metric changes. */
    var collapsed: Set<String> = emptySet()
    var showOnlyUnviewed = false

    /** File summaries expanded inline, kept across metric changes. */
    var expandedSummaries: Set<String> = emptySet()

    /** Whether all available file summaries are shown. */
    var showAllSummaries: Boolean = false

    /** The active row path. */
    var cursor: String? = ""
    var zoom: Double = 1.0

    /** The horizontal pan, or null before the board is first shown so that it leaves room for its summary. */
    var panX: Double? = null
    var panY: Double = 0.0
    var railMode: TreeRailMode? = null
    var railLevel: Int? = null
    var selectedRailKey: String? = null
    var showRail: Boolean = true

    /** Whether the floating source or diff preview follows the hovered or active row. */
    var sourcePreview: Boolean = false

    /** The row whose preview stays open whatever is hovered, even while following is off. */
    var pinnedPreview: String? = null

    /** The preview's width once the reader resized it; null picks one from the board's width. */
    var previewWidth: Int? = null

    /** Where the reader dragged the floating summary card to; null keeps it beside the tree. */
    var summaryPosition: Point? = null
}
