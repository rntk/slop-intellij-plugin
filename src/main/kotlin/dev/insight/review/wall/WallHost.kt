package dev.insight.review.wall

import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.review.ui.AtomRowTransitions
import dev.insight.review.ui.LinkedTextNavigator
import java.awt.Point
import java.awt.Rectangle
import javax.swing.JComponent

/**
 * What the parts of a [WallView] read from it and ask of it. Everything is read live: the zoom, mode and blocks change while the
 * parts stay.
 */
internal interface WallHost {
    val labels: WallLabels
    val chats: WallChats?
    val surface: JComponent
    val mode: WallMode
    val zoom: Double

    /** The blocks in the scope's file order. */
    val views: List<WallView.BlockView>
    val activePath: String?
    val cardMotion: AtomRowTransitions
    val loadChunk: Int
    val totalFilesCount: Int
    val shownFilesCount: Int
    val remainingFilesCount: Int

    /** Measures at 100%. */
    fun metrics(): WallMetrics

    fun activate(view: WallView.BlockView)

    /** Loads the next chunk of files onto the wall. */
    fun loadMore()

    fun chatShown(path: String): Boolean

    fun toggleChat(path: String)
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

    fun textNavigator(
        sourcePath: String?,
        fromChat: Boolean,
    ): LinkedTextNavigator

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
