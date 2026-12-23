package dev.insight.review.wall

import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.links.SymbolCandidate
import dev.insight.review.ui.AtomRowTransitions
import dev.insight.review.ui.LinkedTextNavigator
import kotlinx.coroutines.CoroutineScope
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent

/**
 * What the parts of a [WallView] read from it and ask of it. Everything is read live: the zoom, mode and blocks change while the
 * parts stay.
 */
internal interface WallHost {
    val project: Project?
    val textScope: CoroutineScope?
    val linkHost: WallLinkHost?
    val labels: WallLabels
    val chats: WallChats?
    val surface: JComponent
    val mode: WallMode
    val zoom: Double

    /** The blocks in the scope's file order. */
    val views: List<WallBlockView>
    val activePath: String?
    val cardMotion: AtomRowTransitions
    val loadChunk: Int
    val totalFilesCount: Int
    val shownFilesCount: Int
    val remainingFilesCount: Int

    /** Measures at 100%. */
    fun metrics(): WallMetrics

    fun activate(view: WallBlockView)

    /** Loads the next chunk of files onto the wall. */
    fun loadMore()

    fun chatShown(path: String): Boolean

    fun toggleChat(path: String)

    /** Follows the links in a text of the file at [sourcePath], or of the whole wall. */
    fun textNavigator(
        sourcePath: String?,
        fromChat: Boolean,
    ): LinkedTextNavigator
}

/** Where to open a popup that has no better place: near the top of the part of the wall in view. */
internal fun WallHost.popupAnchor(): RelativePoint {
    val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
    return RelativePoint(surface, Point(visible.x + visible.width / 2, visible.y + JBUI.scale(32)))
}

/** What [WallOverlays] also needs of the wall: where its cards are and how to follow a link. */
internal interface WallOverlayHost : WallHost {
    /** The space between cards at 100%. */
    val gap: Int

    /** Where the card at [path] sits at 100%. */
    fun position(path: String): Point?

    /** Scrolls card [path] to its 1-based [lines]. */
    fun followLink(
        path: String,
        lines: IntRange,
    )

    fun chooseLinkSite(
        sites: WallLinkSites,
        point: RelativePoint,
        onChosen: (WallLinkSite) -> Unit,
    )

    /** Runs [action] when the running zoom or scroll animation ends, or now when there is none. */
    fun whenSettled(action: () -> Unit)
}

/** What [WallNavigation] also needs of the wall: the files it holds and how to add and reveal their cards. */
internal interface WallNavigationHost : WallHost {
    /** Every file of the scope, loaded onto the wall or not. */
    val allPaths: List<String>

    /** The block of the file at [path] as the scope lists it, when it is on the wall. */
    fun shownBlock(path: String): WallBlock?

    /** Freezes the cards' layout, so a card about to join is placed around them. */
    fun arrangeBeforeJoin()

    /** Loads the file at [path] onto the wall; false when it cannot be there. */
    fun ensurePathLoaded(path: String): Boolean

    /** Brings card [path] into view and highlights [rowTarget]. */
    fun revealBlock(
        path: String,
        rowTarget: WallRowTarget?,
        focusSurface: Boolean,
    )

    /** Lists [sites] over their card, or in a popup at [at] when the card has no room. */
    fun showLinkSites(
        sites: WallLinkSites,
        at: RelativePoint?,
    )

    fun chooseDeclaration(
        name: String,
        candidates: List<SymbolCandidate>,
        point: RelativePoint,
        onChosen: (SymbolCandidate) -> Unit,
    )
}

/** What a card, [WallBlockView], also needs of the wall: the state kept for it across rebuilds, and what its controls do. */
internal interface WallBlockHost : WallHost {
    /** Compact blocks by path, with the height (at 100%) each is capped at. */
    val compact: Map<String, Int>

    /** Blocks the skim column shows as their header alone. */
    val folded: Set<String>

    /** How far (at 100%) each compact block's body is scrolled. */
    val scrolls: MutableMap<String, Int>

    /** Horizontal body offsets at 100%, independent of the fixed headers. */
    val horizontalScrolls: MutableMap<String, Int>
    val summaryState: WallSummaryState
    val summaryMotion: AtomRowTransitions

    /** Paths of the open summaries shown as rich text rather than plain rows. */
    val activeSummaryPaths: Set<String>
    val viewportHeight: Int?
    val onContext: ((WallBlock, WallLine?, RelativePoint) -> Unit)?
    val openOnCanvas: ((String) -> Unit)?
    val onRemoveBlock: ((String) -> Unit)?

    /** The height (at 100%) a block turned compact now would be capped at, or null before the page has a viewport. */
    fun compactCap(metrics: WallMetrics): Int?

    /** Whether the file at [path] has a summary to show, or one the wall can ask for. */
    fun hasSummary(path: String): Boolean

    fun canReview(path: String): Boolean

    fun isViewed(path: String): Boolean

    fun highlightedRows(path: String): Set<Int>

    /** [block]'s row colours, once worked out for it. */
    fun rowSpans(block: WallBlock): List<List<WallSpan>?>?

    fun openLine(
        path: String,
        line: WallLine?,
    )

    fun toggleCompact(view: WallBlockView)

    fun toggleSummary(view: WallBlockView)

    fun toggleViewed(view: WallBlockView)

    fun loadMoreLines(path: String)

    /** Records that the reader dragged [view] to [at] (at 100%), which makes the layout theirs. */
    fun blockMoved(
        view: WallBlockView,
        at: Point,
    )

    /** Makes the layout follow [view]'s new height. */
    fun blockResized(view: WallBlockView)

    fun stopAnimation()

    /** Zooms to the card at [path] unless a second click follows. */
    fun focusOnClick(path: String)

    /** A listener that pans the page while a mouse button [accepts] is dragged on [target]. */
    fun panOn(
        target: JComponent,
        accepts: (MouseEvent) -> Boolean,
    ): MouseAdapter

    fun linkSitesPanel(path: String): WallLinkSitesPanel?

    fun placeLinkSites()

    fun showLinkSitesPopup(
        view: WallBlockView,
        sites: WallLinkSites,
    )
}
