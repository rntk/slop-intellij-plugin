package dev.insight.review.ui

import com.intellij.ui.awt.RelativePoint
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.SummaryTextLinkContext
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewedFiles
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeRailCard
import dev.insight.review.TreeRailMode
import dev.insight.review.TreeRailModel
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/** What a Tree board shows. A board never changes it; a page rebuild makes a new board. */
internal class TreeBoardContent(
    val chart: ReviewLineChart,
    val rootLabel: String,
    val diffMode: Boolean = false,
    val fileSummaries: Map<String, String> = emptyMap(),
    val nodeSummaries: Map<String, String> = fileSummaries,
    /** The review's viewed marks, which change while the board shows; null hides the marks. */
    val reviewed: ReviewedFiles? = null,
    val railModel: TreeRailModel? = null,
    val railMode: TreeRailMode = TreeRailMode.TOPICS,
    val allowGroupingRail: Boolean = false,
    val showEmptyRail: Boolean = false,
    /** The focus the board starts with; [TreeBoardPanel.focusSelection] changes it later. */
    val focusSelection: TreeFocusSelection? = null,
)

/** What a Tree board asks of its owner, each time it needs it. A nullable one that is null hides its control. */
internal class TreeBoardActions(
    val open: (String) -> Unit = {},
    val openAt: ((String, Int) -> Unit)? = null,
    val contextMenu: ((ReviewLineChart.Entry) -> JPopupMenu)? = null,
    val railContextMenu: ((TreeRailCard, RelativePoint) -> JPopupMenu)? = null,
    val toggleConnections: ((String) -> Unit)? = null,
    val openConnection: ((String, String, TreeConnectionSite, RelativePoint) -> Unit)? = null,
    val toggleFocus: ((String, Boolean) -> Unit)? = null,
    val clearFocus: (() -> Unit)? = null,
    /** Briefs a file and each of its links beside the Tree rows, or hides them. */
    val toggleBriefs: ((String) -> Unit)? = null,
    val markViewed: ((List<String>, Boolean) -> Unit)? = null,
    val railModeChanged: (TreeRailMode) -> Unit = {},
    val railLevelChanged: (Int?) -> Unit = {},
    val summaryLinkNavigator: ((String) -> ContextualLinkedTextNavigator)? = null,
    val summaryLinkContext: ((String?, List<String>) -> SummaryTextLinkContext?)? = null,
    val summaryFileMenuItems: ((String, IntRange?) -> List<JMenuItem>)? = null,
    /** Builds a preview's viewer; null uses the IDE's read-only editor or diff viewer. */
    val createPreviewViewer: ((ReviewSource) -> JComponent)? = null,
)
