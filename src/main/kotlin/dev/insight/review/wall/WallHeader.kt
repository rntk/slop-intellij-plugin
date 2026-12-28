package dev.insight.review.wall

import com.intellij.ui.ColorUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JLabel
import javax.swing.JPanel
import kotlin.math.roundToInt

/** What a wall does for the controls of its [WallHeader]. */
internal interface WallHeaderActions {
    fun resetZoom()

    fun switchMode()

    fun toggleOnlyUnviewed()

    fun toggleAllViewed()

    fun toggleAllSummaries()

    fun loadMore()

    fun showAll()

    /** Opens the host's context picker over every file open on the wall, at [at]. */
    fun openContext(at: RelativePoint)

    fun toggleCanvasChat()
}

/** The row above a wall: what it shows, its zoom, and the links that act on the wall as a whole. */
internal class WallHeader(
    private val labels: WallLabels,
    mode: WallMode,
    hasChats: Boolean,
    private val loadChunk: Int,
    actions: WallHeaderActions,
) {
    private val label =
        JLabel().apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBFont.small()
        }
    private val zoomLabel =
        JLabel("100%").apply {
            name = "${labels.id}-zoom"
            foreground = ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.8)
            font = WallPaint.headerControlFont()
            toolTipText = "Zoom; click for 100% (${WALL_MENU_KEY}0)"
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        actions.resetZoom()
                    }
                },
            )
        }
    private val allLink = ActionLink(labels.showAll) { actions.showAll() }.apply { font = WallPaint.headerControlFont() }
    private val contextLink: ActionLink =
        ActionLink("Context") { actions.openContext(RelativePoint.getSouthWestOf(contextLink)) }.apply {
            name = "${labels.id}-context"
            font = WallPaint.headerControlFont()
            toolTipText = "Pick a scope over every file open on the wall: summarize, chat, open elsewhere or use Git"
            isVisible = false
        }

    /** Unfolds the wall's own chat about all its files; there only with chats. */
    private val canvasChatLink =
        ActionLink(labels.canvasChatLink) { actions.toggleCanvasChat() }.apply {
            name = "${labels.id}-canvas-chat-link"
            font = WallPaint.headerControlFont()
            toolTipText = labels.canvasChatLinkTooltip
            isVisible = hasChats
        }

    /** Switches between the cards and the skim column. */
    private val modeLink =
        ActionLink("") { actions.switchMode() }.apply {
            name = "${labels.id}-mode"
            font = WallPaint.headerControlFont()
        }

    /** Filters the wall to unviewed files when it tracks those. */
    private val unviewedLink =
        ActionLink("") { actions.toggleOnlyUnviewed() }.apply {
            name = "${labels.id}-unviewed"
            font = WallPaint.headerControlFont()
            isVisible = false
        }

    /** Marks every reviewable file on the wall viewed, or unviewed when all are already viewed. */
    private val markAllViewedLink =
        ActionLink("Mark all viewed") { actions.toggleAllViewed() }.apply {
            name = "${labels.id}-mark-all-viewed"
            font = WallPaint.headerControlFont()
            toolTipText = "Mark all files on this wall as viewed"
            isVisible = false
        }

    /** Shows the summary of every file that has one above its rows, or hides them again; never asks for new summaries. */
    private val summariesLink =
        ActionLink("Summaries") { actions.toggleAllSummaries() }.apply {
            name = "${labels.id}-summaries"
            font = WallPaint.headerControlFont()
            isVisible = false
        }

    /** Loads the next chunk of files when a large wall is chunked. */
    private val loadMoreLink =
        ActionLink("") { actions.loadMore() }.apply {
            name = "${labels.id}-load-more"
            font = WallPaint.headerControlFont()
            isVisible = false
        }

    init {
        showMode(mode)
        showFilter(onlyUnviewed = false)
    }

    val panel =
        JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
            isOpaque = false
            add(label)
            add(zoomLabel)
            for (control in listOf(
                modeLink,
                unviewedLink,
                markAllViewedLink,
                summariesLink,
                loadMoreLink,
                allLink,
                contextLink,
                canvasChatLink,
            )) {
                add(WallHeaderDivider(control))
                add(control)
            }
        }

    /** What the wall shows, in words. */
    val text: String get() = label.text

    fun showZoom(zoom: Double) {
        zoomLabel.text = "${(zoom * 100).roundToInt()}%"
    }

    fun showMode(mode: WallMode) {
        val skim = mode == WallMode.SKIM
        modeLink.text = if (skim) "Cards" else "Skim"
        modeLink.toolTipText =
            if (skim) {
                "Lay the files out as movable cards on a canvas (M)"
            } else {
                "Read every file whole in one column, like git diff (M)"
            }
        label.toolTipText = if (skim) labels.skimControls else labels.controls
    }

    /** Names the scope [title] of [total] files, and offers to load the rest when only [shown] of them are on the wall. */
    fun showFiles(
        title: String,
        total: Int,
        shown: Int,
        onlyUnviewed: Boolean,
    ) {
        val remaining = (total - shown).coerceAtLeast(0)
        val base = labels.header(title, total).let { if (onlyUnviewed) "$it · unviewed only" else it }
        if (remaining > 0) {
            label.text = "$base · $shown shown"
            loadMoreLink.text = wallLoadMoreHeaderText(shown, total, loadChunk)
            loadMoreLink.toolTipText = "Load up to $loadChunk more files onto the wall"
            loadMoreLink.isVisible = true
        } else {
            label.text = base
            loadMoreLink.isVisible = false
        }
    }

    fun offerFilter(available: Boolean) {
        unviewedLink.isVisible = available
    }

    fun showFilter(onlyUnviewed: Boolean) {
        val (text, tooltip) = wallUnviewedLink(onlyUnviewed)
        unviewedLink.text = text
        unviewedLink.toolTipText = tooltip
    }

    fun showMarkAll(
        available: Boolean,
        allViewed: Boolean,
    ) {
        markAllViewedLink.isVisible = available
        val (text, tooltip) = wallMarkAllViewedLink(allViewed)
        markAllViewedLink.text = text
        markAllViewedLink.toolTipText = tooltip
    }

    fun showSummaries(
        available: Boolean,
        allShown: Boolean,
    ) {
        summariesLink.isVisible = available
        if (allShown) {
            summariesLink.text = "Hide summaries"
            summariesLink.toolTipText = "Hide the summary above every file's rows"
        } else {
            summariesLink.text = "Summaries"
            summariesLink.toolTipText = "Show the summary of every file that has one above its rows"
        }
    }

    fun offerAll(available: Boolean) {
        allLink.isVisible = available
    }

    fun offerContext(available: Boolean) {
        contextLink.isVisible = available
    }

    fun showCanvasChat(open: Boolean) {
        canvasChatLink.text = if (open) CANVAS_CHAT_HIDE else labels.canvasChatLink
    }

    private companion object {
        const val CANVAS_CHAT_HIDE = "Hide chat"
    }
}
