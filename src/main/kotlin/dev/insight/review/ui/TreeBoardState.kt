package dev.insight.review.ui

import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewTreeBoard
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeBoardScope
import dev.insight.review.TreeBoardViewport
import dev.insight.review.TreeBriefs
import java.awt.Color

/** What the tree canvas's geometry and painters read from the board. Every value is live, so callers never keep one. */
internal interface TreeBoardState {
    val chart: ReviewLineChart
    val rootLabel: String
    val scope: TreeBoardScope
    val board: ReviewTreeBoard get() = scope.board
    val viewport: TreeBoardViewport
    val accentColor: Color

    val cursorIndex: Int
    val hoveredIndex: Int
    val focusSelection: TreeFocusSelection?
    val connectionSelection: TreeConnectionSelection?
    val briefs: TreeBriefs?
    val pinnedPreviewPath: String?
    val fileSummaries: Map<String, String>
    val expandedSummaryPaths: Set<String>
    val isRailVisible: Boolean

    /** Which row buttons the board offers at all. */
    val offersFocus: Boolean
    val offersConnections: Boolean
    val offersBriefs: Boolean

    /** The Topic or Group family of file [path], while the rail shows. */
    fun railFamily(path: String): String?

    fun canMarkViewed(node: TreeBoardNode): Boolean
}
